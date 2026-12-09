// Dart - test/mcp_oauth_test.dart - PKCE vector, token parsing, loopback flow
//
// Host-only: the token endpoint is faked and the "browser" is an HttpClient
// GET to the loopback redirect, exactly like a Custom Tab landing there.
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/mcp.dart';
import 'package:mobile_agent/core/mcp_oauth.dart';

void main() {
  group('pkce', () {
    test('RFC 7636 test vector', () {
      expect(
        McpOAuth.challengeFor(
            'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk'),
        'E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM',
      );
    });

    test('pair verifies and uses the allowed charset', () {
      final (verifier, challenge) = McpOAuth.pkcePair();
      expect(verifier.length, 43);
      expect(challenge, McpOAuth.challengeFor(verifier));
      expect(verifier, isNot(contains('=')));
      expect(challenge, isNot(contains('+')));
    });
  });

  group('token endpoint', () {
    test('refresh parses tokens and surfaces Google errors', () async {
      Map<String, String>? seenForm;
      final oauth = McpOAuth(
        tokenPost: (url, form) async {
          seenForm = form;
          return (
            200,
            jsonEncode({
              'access_token': 'ya29.new',
              'refresh_token': 'rt-2',
              'expires_in': 3599,
              'scope': 'https://www.googleapis.com/auth/calendar',
            }),
          );
        },
      );
      final tokens =
          await oauth.refresh('cid', 'rt-1', clientSecret: 'shh');
      expect(tokens.accessToken, 'ya29.new');
      expect(tokens.refreshToken, 'rt-2');
      expect(tokens.scopes, ['https://www.googleapis.com/auth/calendar']);
      expect(tokens.expiryMs, greaterThan(DateTime.now().millisecondsSinceEpoch));
      expect(seenForm, {
        'client_id': 'cid',
        'client_secret': 'shh',
        'refresh_token': 'rt-1',
        'grant_type': 'refresh_token',
      });

      final failing = McpOAuth(
        tokenPost: (url, form) async => (
          400,
          jsonEncode({
            'error': 'invalid_grant',
            'error_description': 'Token has been expired or revoked.',
          }),
        ),
      );
      await expectLater(
        failing.refresh('cid', 'rt-dead'),
        throwsA(isA<McpException>().having(
            (e) => e.message, 'message', contains('expired or revoked'))),
      );
    });
  });

  group('sign-in loopback flow', () {
    test('browser redirect lands, code exchanges with matching verifier',
        () async {
      late Map<String, String> authQuery;
      late Map<String, String> tokenForm;
      final oauth = McpOAuth(
        tokenPost: (url, form) async {
          tokenForm = form;
          return (
            200,
            jsonEncode({
              'access_token': 'ya29.x',
              'refresh_token': 'rt-x',
              'expires_in': 3600,
            }),
          );
        },
      );
      final client = HttpClient();
      addTearDown(() => client.close(force: true));
      final tokens = await oauth.signIn(
        clientId: 'cid.apps.googleusercontent.com',
        clientSecret: 'shh',
        scopes: const ['https://www.googleapis.com/auth/calendar'],
        open: (authUrl) async {
          authQuery = Uri.parse(authUrl).queryParameters;
          final redirect = authQuery['redirect_uri']!;
          final uri = Uri.parse(redirect).replace(queryParameters: {
            'code': '4/test-code',
            'state': authQuery['state']!,
          });
          final request = await client.getUrl(uri);
          final response = await request.close();
          await response.drain<void>();
        },
      );
      expect(tokens.accessToken, 'ya29.x');
      expect(tokens.refreshToken, 'rt-x');
      expect(authQuery['response_type'], 'code');
      expect(authQuery['code_challenge_method'], 'S256');
      expect(authQuery['access_type'], 'offline');
      // The exchanged verifier must hash to the advertised challenge.
      expect(
        McpOAuth.challengeFor(tokenForm['code_verifier']!),
        authQuery['code_challenge'],
      );
      expect(tokenForm['grant_type'], 'authorization_code');
      expect(tokenForm['client_secret'], 'shh');
      expect(tokenForm['code'], '4/test-code');
    });

    test('android redirect lands via deep link, no secret sent', () async {
      expect(
        McpOAuth.androidRedirectUriFor('123-abc.apps.googleusercontent.com'),
        'com.googleusercontent.apps.123-abc:/oauth2redirect',
      );
      late Map<String, String> tokenForm;
      final oauth = McpOAuth(
        tokenPost: (url, form) async {
          tokenForm = form;
          return (
            200,
            jsonEncode({
              'access_token': 'ya29.android',
              'refresh_token': 'rt-android',
              'expires_in': 3600,
            }),
          );
        },
      );
      final tokens = await oauth.signIn(
        clientId: '123-abc.apps.googleusercontent.com',
        androidRedirect: true,
        scopes: const ['https://www.googleapis.com/auth/calendar'],
        open: (authUrl) async {
          final authQuery = Uri.parse(authUrl).queryParameters;
          final redirect = authQuery['redirect_uri']!;
          McpOAuth.deliverRedirect(
            Uri.parse(redirect).replace(queryParameters: {
              'code': '4/android-code',
              'state': authQuery['state']!,
            }).toString(),
          );
        },
      );
      expect(tokens.accessToken, 'ya29.android');
      expect(tokenForm['redirect_uri'],
          'com.googleusercontent.apps.123-abc:/oauth2redirect');
      expect(tokenForm.containsKey('client_secret'), isFalse);
      expect(tokenForm['code'], '4/android-code');
    });

    test('a Google error redirect surfaces without exchanging', () async {
      var exchanged = false;
      final oauth = McpOAuth(
        tokenPost: (url, form) async {
          exchanged = true;
          return (200, '{}');
        },
      );
      final client = HttpClient();
      addTearDown(() => client.close(force: true));
      await expectLater(
        oauth.signIn(
          clientId: 'cid',
          scopes: const ['scope'],
          open: (authUrl) async {
            final q = Uri.parse(authUrl).queryParameters;
            final uri = Uri.parse(q['redirect_uri']!).replace(
              queryParameters: {
                'error': 'access_denied',
                'state': q['state']!,
              },
            );
            final request = await client.getUrl(uri);
            await (await request.close()).drain<void>();
          },
        ),
        throwsA(isA<McpException>().having(
            (e) => e.message, 'message', contains('access_denied'))),
      );
      expect(exchanged, isFalse);
    });

    test('wrong state is rejected without exchanging', () async {
      var exchanged = false;
      final oauth = McpOAuth(
        tokenPost: (url, form) async {
          exchanged = true;
          return (200, '{}');
        },
      );
      final client = HttpClient();
      addTearDown(() => client.close(force: true));
      await expectLater(
        oauth.signIn(
          clientId: 'cid',
          scopes: const ['scope'],
          open: (authUrl) async {
            final q = Uri.parse(authUrl).queryParameters;
            final uri = Uri.parse(q['redirect_uri']!).replace(
              queryParameters: {'code': 'x', 'state': 'forged'},
            );
            final request = await client.getUrl(uri);
            await (await request.close()).drain<void>();
          },
        ),
        throwsA(isA<McpException>()),
      );
      expect(exchanged, isFalse);
    });
  });
}
