// Dart - lib/core/mcp_oauth.dart - Google OAuth sign-in for MCP servers
//
// Installed-app flow with PKCE: the browser (Custom Tab) does the consent
// screen; Desktop clients land on a loopback HTTP server, Android clients
// land via deep link (deliverRedirect). Desktop endpoints also require the
// client secret on exchange + refresh (not treated as confidential for
// installed apps); Android clients are secretless. The refresh token is
// what makes this usable: access tokens live ~1h, McpClient refreshes them.
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:crypto/crypto.dart';
import 'package:flutter/widgets.dart';

import 'mcp.dart';

class McpOAuthTokens {
  const McpOAuthTokens({
    required this.accessToken,
    this.refreshToken = '',
    required this.expiryMs,
    this.scopes = const [],
  });

  final String accessToken;
  final String refreshToken;
  final int expiryMs;

  /// Scopes Google actually granted (may be narrower than requested when
  /// the user unticks permissions on the consent screen).
  final List<String> scopes;
}

typedef McpTokenPost = Future<(int, String)> Function(
  Uri url,
  Map<String, String> form,
);

class McpOAuth {
  McpOAuth({McpTokenPost? tokenPost}) : _post = tokenPost ?? _httpPost;

  final McpTokenPost _post;

  static const _authEndpoint = 'https://accounts.google.com/o/oauth2/v2/auth';
  static const _tokenEndpoint = 'https://oauth2.googleapis.com/token';

  static String _b64url(List<int> bytes) =>
      base64UrlEncode(bytes).replaceAll('=', '');

  static String challengeFor(String verifier) =>
      _b64url(sha256.convert(utf8.encode(verifier)).bytes);

  static (String, String) pkcePair([Random? random]) {
    final r = random ?? Random.secure();
    final verifier = _b64url(List<int>.generate(32, (_) => r.nextInt(256)));
    return (verifier, challengeFor(verifier));
  }

  static Future<(int, String)> _httpPost(
    Uri url,
    Map<String, String> form,
  ) async {
    final client = HttpClient();
    try {
      final request = await client.postUrl(url);
      request.headers.contentType = ContentType(
        'application',
        'x-www-form-urlencoded',
      );
      request.write(Uri(queryParameters: form).query);
      final response =
          await request.close().timeout(const Duration(seconds: 30));
      final body = await response.transform(utf8.decoder).join();
      return (response.statusCode, body);
    } finally {
      client.close(force: true);
    }
  }

  Future<McpOAuthTokens> _tokenRequest(Map<String, String> form) async {
    final (status, body) = await _post(Uri.parse(_tokenEndpoint), form);
    Object? decoded;
    try {
      decoded = jsonDecode(body);
    } catch (_) {}
    if (status != 200 || decoded is! Map) {
      final message = decoded is Map
          ? (decoded['error_description'] ?? decoded['error'])
          : null;
      throw McpException(
          'Token request failed: ${message ?? 'HTTP $status'}');
    }
    final access = (decoded['access_token'] ?? '').toString();
    if (access.isEmpty) {
      throw McpException('Token response had no access token.');
    }
    final expiresIn = (decoded['expires_in'] as num?)?.toInt() ?? 3600;
    return McpOAuthTokens(
      accessToken: access,
      refreshToken: (decoded['refresh_token'] ?? '').toString(),
      expiryMs:
          DateTime.now().millisecondsSinceEpoch + expiresIn * 1000,
      scopes: (decoded['scope'] ?? '')
          .toString()
          .split(' ')
          .where((s) => s.isNotEmpty)
          .toList(),
    );
  }

  Future<McpOAuthTokens> refresh(String clientId, String refreshToken,
          {String clientSecret = ''}) =>
      _tokenRequest({
        'client_id': clientId,
        if (clientSecret.isNotEmpty) 'client_secret': clientSecret,
        'refresh_token': refreshToken,
        'grant_type': 'refresh_token',
      });

  /// Deep links delivered by MainActivity (Android-client OAuth redirect).
  static final StreamController<String> _redirects =
      StreamController<String>.broadcast();

  static void deliverRedirect(String uri) {
    if (!_redirects.isClosed) {
      _redirects.add(uri);
    }
  }

  /// Redirect URI Google expects for an Android-type client: the client ID
  /// with its domain suffix swapped for the googleusercontent scheme.
  static String androidRedirectUriFor(String clientId) {
    const suffix = '.apps.googleusercontent.com';
    final bare = clientId.endsWith(suffix)
        ? clientId.substring(0, clientId.length - suffix.length)
        : clientId;
    return 'com.googleusercontent.apps.$bare:/oauth2redirect';
  }

  /// Full browser sign-in. [open] receives the Google consent URL (in the
  /// app: a Custom Tab). Desktop clients land on the loopback server;
  /// Android clients land via deep link (see deliverRedirect).
  Future<McpOAuthTokens> signIn({
    required String clientId,
    String clientSecret = '',
    required List<String> scopes,
    required Future<void> Function(String url) open,
    bool androidRedirect = false,
    Duration timeout = const Duration(minutes: 5),
  }) async {
    HttpServer? server;
    StreamSubscription<String>? sub;
    try {
      final String redirectUri;
      if (androidRedirect) {
        redirectUri = androidRedirectUriFor(clientId);
      } else {
        server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
        redirectUri = 'http://127.0.0.1:${server.port}/';
      }
      final (verifier, challenge) = pkcePair();
      final random = Random.secure();
      final state =
          _b64url(List<int>.generate(16, (_) => random.nextInt(256)));
      final authUrl = Uri.parse(_authEndpoint).replace(
        queryParameters: {
          'client_id': clientId,
          'redirect_uri': redirectUri,
          'response_type': 'code',
          'scope': scopes.join(' '),
          'access_type': 'offline',
          'prompt': 'consent',
          'code_challenge': challenge,
          'code_challenge_method': 'S256',
          'state': state,
        },
      ).toString();

      String? code;
      String? error;
      final done = Completer<void>();
      void finish(Map<String, String> q) {
        if (q['error'] != null) {
          error = q['error'];
        } else {
          code = q['code'];
        }
        if (!done.isCompleted) {
          done.complete();
        }
      }

      if (androidRedirect) {
        sub = _redirects.stream.listen((uri) {
          final q = Uri.tryParse(uri)?.queryParameters;
          if (q == null || q['state'] != state) {
            return;
          }
          finish(q);
        });
      } else {
        server!.listen((request) async {
          try {
            final q = request.uri.queryParameters;
            request.response.headers.contentType = ContentType.html;
            if (q['state'] != state) {
              request.response.statusCode = 400;
              request.response
                  .write('Bad state. Return to Mobile Agent.');
              if (!done.isCompleted) {
                done.complete();
              }
            } else {
              request.response.write(
                  'Signed in. Return to Mobile Agent — you can close this tab.');
              finish(q);
            }
            await request.response.close();
          } finally {
            if (!done.isCompleted) {
              done.complete();
            }
          }
        });
      }

      await open(authUrl);
      // Back in the app with no redirect = tab closed/abandoned. Cancel
      // promptly instead of sitting on "Working…" until the timeout,
      // with a grace window for a genuine deep-link delivery to land.
      var cancelled = false;
      final watcher = _ResumeWatcher(() {
        Future.delayed(const Duration(milliseconds: 700), () {
          if (!done.isCompleted && code == null && error == null) {
            cancelled = true;
            done.complete();
          }
        });
      });
      try {
        WidgetsBinding.instance.addObserver(watcher);
      } catch (_) {}
      try {
        await done.future.timeout(timeout);
      } on TimeoutException {
        throw McpException('Sign-in timed out. Try again.');
      } finally {
        try {
          WidgetsBinding.instance.removeObserver(watcher);
        } catch (_) {}
      }
      if (cancelled) {
        throw McpException('Sign-in cancelled.');
      }
      if (error != null) {
        throw McpException('Google sign-in failed: $error');
      }
      if (code == null) {
        throw McpException('Google sign-in returned no code.');
      }
      return _tokenRequest({
        'client_id': clientId,
        if (clientSecret.isNotEmpty) 'client_secret': clientSecret,
        'code': code!,
        'code_verifier': verifier,
        'redirect_uri': redirectUri,
        'grant_type': 'authorization_code',
      });
    } finally {
      await sub?.cancel();
      await server?.close(force: true);
    }
  }
}

/// Fires when the app comes back to the foreground (browser tab closed or
/// abandoned without a redirect).
class _ResumeWatcher extends Object with WidgetsBindingObserver {
  _ResumeWatcher(this._onResume);

  final void Function() _onResume;

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _onResume();
    }
  }
}
