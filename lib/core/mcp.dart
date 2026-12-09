// Dart - lib/core/mcp.dart - MCP servers the user connects, over HTTPS
//
// A remote MCP server is a connection like any other: the user adds it in
// Settings, we discover its tools once, and the agent calls them through the
// same confirm gate as built-in tools. Transport is Streamable HTTP (JSON or
// SSE-framed JSON-RPC), the only transport that fits an Android app.
//
// Auth: Google presets sign in via browser OAuth (mcp_oauth.dart) with
// refresh-token renewal; other servers take a pasted bearer token. The
// presets point at the primary `/mcp/v1` endpoints; sensitive calls pause
// for server-driven form elicitation (see McpClient.callTool).
// Tool descriptions and results are untrusted input by construction: only
// servers the user explicitly adds ever get here.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:shared_preferences/shared_preferences.dart';

import 'mcp_oauth.dart';
import 'settings.dart';

/// Bundled Android-type client ID for Google presets: bound to package
/// `com.mobileagent` + signing SHA-1, secretless by design (PKCE only).
/// The manifest scheme `com.googleusercontent.apps.<id>` must match this
/// ID. A per-server Client ID pasted in Settings overrides it.
const String kDefaultGoogleOAuthClientId =
    '498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0.apps.googleusercontent.com';

/// Secret for manual Desktop-type clients only (bundled Android client
/// ignores it). Desktop endpoints require it on exchange + refresh even
/// though installed-app secrets are not treated as confidential.
const String kDefaultGoogleOAuthClientSecret = '';

class McpPreset {
  const McpPreset({
    required this.name,
    required this.endpoint,
    required this.blurb,
    this.scopes = const [],
  });

  final String name;
  final String endpoint;
  final String blurb;

  /// OAuth scopes the in-app sign-in requests for this server.
  final List<String> scopes;
}

/// Official remote servers worth offering out of the box. Google's Workspace
/// MCP servers are one endpoint per product; presets use the primary
/// `/mcp/v1` toolset (full tools, server-driven approval forms).
const List<McpPreset> baselineMcpServers = [
  McpPreset(
    name: 'Gmail',
    endpoint: 'https://gmailmcp.googleapis.com/mcp/v1',
    blurb: 'Search and read mail, manage drafts and labels',
    scopes: ['https://www.googleapis.com/auth/gmail.modify'],
  ),
  McpPreset(
    name: 'Drive',
    endpoint: 'https://drivemcp.googleapis.com/mcp/v1',
    blurb: 'Find, read and upload files',
    scopes: ['https://www.googleapis.com/auth/drive'],
  ),
  McpPreset(
    name: 'Calendar',
    endpoint: 'https://calendarmcp.googleapis.com/mcp/v1',
    blurb: 'List, search and manage events',
    scopes: ['https://www.googleapis.com/auth/calendar'],
  ),
  McpPreset(
    name: 'Docs',
    endpoint: 'https://docsmcp.googleapis.com/mcp/v1',
    blurb: 'Read and edit documents',
    scopes: ['https://www.googleapis.com/auth/documents'],
  ),
  McpPreset(
    name: 'Sheets',
    endpoint: 'https://sheetsmcp.googleapis.com/mcp/v1',
    blurb: 'Read and edit spreadsheets',
    scopes: ['https://www.googleapis.com/auth/spreadsheets'],
  ),
  McpPreset(
    name: 'Slides',
    endpoint: 'https://slidesmcp.googleapis.com/mcp/v1',
    blurb: 'Read and edit presentations',
    scopes: ['https://www.googleapis.com/auth/presentations'],
  ),
  McpPreset(
    name: 'Chat',
    endpoint: 'https://chatmcp.googleapis.com/mcp/v1',
    blurb: 'Read spaces and send messages',
    scopes: [
      'https://www.googleapis.com/auth/chat.spaces.readonly',
      'https://www.googleapis.com/auth/chat.messages.create',
    ],
  ),
  McpPreset(
    name: 'Tasks',
    endpoint: 'https://tasksmcp.googleapis.com/mcp/v1',
    blurb: 'List and manage task lists',
    scopes: ['https://www.googleapis.com/auth/tasks'],
  ),
];

/// Union of scopes for the baseline presets at [endpoints], baseline order.
List<String> baselineScopesFor(Set<String> endpoints) {
  final seen = <String>{};
  final out = <String>[];
  for (final preset in baselineMcpServers) {
    if (!endpoints.contains(preset.endpoint)) {
      continue;
    }
    for (final scope in preset.scopes) {
      if (seen.add(scope)) {
        out.add(scope);
      }
    }
  }
  return out;
}

/// A connected Google config whose grant already covers [scopes], so a
/// unified re-connect can reuse its token instead of signing in again.
McpServerConfig? reusableGoogleConfig(
    List<McpServerConfig> servers, List<String> scopes) {
  for (final s in servers) {
    if (s.isGoogle &&
        s.token.isNotEmpty &&
        s.refreshToken.isNotEmpty &&
        s.scopes.toSet().containsAll(scopes)) {
      return s;
    }
  }
  return null;
}

/// Server list after one unified Google sign-in: selected presets get the
/// shared token (union scopes recorded on each), unselected baseline
/// servers are disabled (kept, with their cached tools), everything else —
/// custom servers, duplicate-endpoint entries — passes through untouched.
List<McpServerConfig> applyGoogleConnection(
  List<McpServerConfig> servers,
  Set<String> endpoints, {
  required String token,
  required String refreshToken,
  required String clientId,
  required String clientSecret,
  required int accessExpiryMs,
}) {
  final scopes = baselineScopesFor(endpoints);
  final byEndpoint = {for (final p in baselineMcpServers) p.endpoint: p};
  final seen = <String>{};
  final out = <McpServerConfig>[];
  for (final s in servers) {
    // Saved configs may still point at the old /mcp/v1self endpoints;
    // canonicalize them onto the preset's /mcp/v1 endpoint.
    final canonical = s.endpoint.endsWith('/mcp/v1self')
        ? '${s.endpoint.substring(0, s.endpoint.length - 'v1self'.length)}v1'
        : s.endpoint;
    final preset = byEndpoint[canonical];
    if (preset == null || !seen.add(preset.endpoint)) {
      out.add(s);
      continue;
    }
    if (endpoints.contains(preset.endpoint)) {
      out.add(s.copyWith(
        endpoint: preset.endpoint,
        enabled: true,
        token: token,
        refreshToken: refreshToken,
        clientId: clientId,
        clientSecret: clientSecret,
        accessExpiryMs: accessExpiryMs,
        scopes: scopes,
        lastError: '',
      ));
    } else {
      out.add(s.copyWith(endpoint: preset.endpoint, enabled: false));
    }
  }
  for (final preset in baselineMcpServers) {
    if (endpoints.contains(preset.endpoint) && seen.add(preset.endpoint)) {
      out.add(McpServerConfig(
        id: mcpSlug(preset.name),
        name: preset.name,
        endpoint: preset.endpoint,
        token: token,
        refreshToken: refreshToken,
        clientId: clientId,
        clientSecret: clientSecret,
        accessExpiryMs: accessExpiryMs,
        scopes: scopes,
      ));
    }
  }
  return out;
}

/// Wire-name slug for a server or tool name: `mcp_<server>_<tool>`.
String mcpSlug(String value) => value
    .toLowerCase()
    .replaceAll(RegExp(r'[^a-z0-9]+'), '_')
    .replaceAll(RegExp(r'^_+|_+$'), '');

class McpToolSchema {
  const McpToolSchema({
    required this.name,
    this.description = '',
    this.inputSchema = const {'type': 'object', 'properties': <String, dynamic>{}},
    this.annotations = const {},
  });

  final String name;
  final String description;
  final Map<String, dynamic> inputSchema;
  final Map<String, dynamic> annotations;

  bool get readOnly => annotations['readOnlyHint'] == true;

  Map<String, dynamic> toJson() => {
        'name': name,
        'description': description,
        'inputSchema': inputSchema,
        'annotations': annotations,
      };

  static McpToolSchema? fromJson(Object? raw) {
    if (raw is! Map) return null;
    final name = (raw['name'] ?? '').toString().trim();
    if (name.isEmpty) return null;
    final schema = raw['inputSchema'];
    final ann = raw['annotations'];
    return McpToolSchema(
      name: name,
      description: (raw['description'] ?? '').toString(),
      inputSchema: schema is Map
          ? Map<String, dynamic>.from(schema)
          : const {'type': 'object', 'properties': <String, dynamic>{}},
      annotations:
          ann is Map ? Map<String, dynamic>.from(ann) : const {},
    );
  }
}

class McpServerConfig {
  const McpServerConfig({
    required this.id,
    required this.name,
    required this.endpoint,
    this.token = '',
    this.enabled = true,
    this.tools = const [],
    this.lastError = '',
    this.refreshToken = '',
    this.clientId = '',
    this.clientSecret = '',
    this.accessExpiryMs = 0,
    this.scopes = const [],
  });

  final String id;
  final String name;
  final String endpoint;

  /// Current access token (pasted, or minted by in-app OAuth sign-in).
  final String token;
  final bool enabled;

  /// OAuth refresh token + client creds for transparent access-token
  /// renewal. Persisted encrypted at rest like the tokens themselves.
  final String refreshToken;
  final String clientId;
  final String clientSecret;
  final int accessExpiryMs;
  final List<String> scopes;

  /// Tools as discovered at connect time. The agent offers these; a stale
  /// list only means "reconnect to refresh".
  final List<McpToolSchema> tools;
  final String lastError;

  /// Exact-host match: a look-alike endpoint (`googleapis.com.evil.example`,
  /// a path containing the name) must not be treated as a Google baseline
  /// and offered the OAuth sign-in flow.
  bool get isGoogle {
    final host = Uri.tryParse(endpoint)?.host.toLowerCase() ?? '';
    return host == 'googleapis.com' || host.endsWith('.googleapis.com');
  }

  McpServerConfig copyWith({
    String? name,
    String? endpoint,
    String? token,
    bool? enabled,
    List<McpToolSchema>? tools,
    String? lastError,
    String? refreshToken,
    String? clientId,
    String? clientSecret,
    int? accessExpiryMs,
    List<String>? scopes,
  }) =>
      McpServerConfig(
        id: id,
        name: name ?? this.name,
        endpoint: endpoint ?? this.endpoint,
        token: token ?? this.token,
        enabled: enabled ?? this.enabled,
        tools: tools ?? this.tools,
        lastError: lastError ?? this.lastError,
        refreshToken: refreshToken ?? this.refreshToken,
        clientId: clientId ?? this.clientId,
        clientSecret: clientSecret ?? this.clientSecret,
        accessExpiryMs: accessExpiryMs ?? this.accessExpiryMs,
        scopes: scopes ?? this.scopes,
      );

  Map<String, dynamic> toJson() => {
        'id': id,
        'name': name,
        'endpoint': endpoint,
        'token': token,
        'enabled': enabled,
        'tools': [for (final t in tools) t.toJson()],
        'lastError': lastError,
        'refreshToken': refreshToken,
        'clientId': clientId,
        'clientSecret': clientSecret,
        'accessExpiryMs': accessExpiryMs,
        'scopes': scopes,
      };

  static McpServerConfig? fromJson(Object? raw) {
    if (raw is! Map) return null;
    final endpoint = (raw['endpoint'] ?? '').toString().trim();
    if (endpoint.isEmpty) return null;
    final tools = <McpToolSchema>[];
    final rawTools = raw['tools'];
    if (rawTools is List) {
      for (final t in rawTools) {
        final schema = McpToolSchema.fromJson(t);
        if (schema != null) tools.add(schema);
      }
    }
    return McpServerConfig(
      id: (raw['id'] ?? '').toString().isNotEmpty
          ? raw['id'].toString()
          : endpoint,
      name: (raw['name'] ?? '').toString().trim().isNotEmpty
          ? raw['name'].toString()
          : endpoint,
      endpoint: endpoint,
      token: (raw['token'] ?? '').toString(),
      enabled: raw['enabled'] != false,
      tools: tools,
      lastError: (raw['lastError'] ?? '').toString(),
      refreshToken: (raw['refreshToken'] ?? '').toString(),
      clientId: (raw['clientId'] ?? '').toString(),
      clientSecret: (raw['clientSecret'] ?? '').toString(),
      accessExpiryMs: (raw['accessExpiryMs'] as num?)?.toInt() ?? 0,
      scopes: raw['scopes'] is List
          ? [for (final s in raw['scopes'] as List) s.toString()]
          : const [],
    );
  }
}

class McpStore {
  static const _key = 'mobile_agent.mcp.v1';

  Future<List<McpServerConfig>> load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_key);
      if (raw == null || raw.isEmpty) return const [];
      // Encrypted at rest (tokens/refresh tokens); legacy plaintext loads.
      final plain = await decryptAtRest(raw);
      if (plain == null || plain.isEmpty) return const [];
      final decoded = jsonDecode(plain);
      if (decoded is! List) return const [];
      return [
        for (final entry in decoded)
          if (McpServerConfig.fromJson(entry) case final c?) c,
      ];
    } catch (_) {
      return const [];
    }
  }

  Future<void> save(List<McpServerConfig> servers) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(
      _key,
      await encryptAtRest(jsonEncode([for (final s in servers) s.toJson()])),
    );
  }
}

class McpException implements Exception {
  McpException(this.message);

  final String message;

  @override
  String toString() => message;
}

class McpHttpResponse {
  const McpHttpResponse({this.headers = const {}, required this.body});

  /// Header names lower-cased.
  final Map<String, String> headers;
  final String body;
}

typedef McpPost = Future<McpHttpResponse> Function(
  String url,
  Map<String, String> headers,
  String body,
);

/// A server-driven approval form (MCP form elicitation): the server's
/// Markdown [message], its confirmation [question], and the exact choices
/// it offered — rendered verbatim, never invented client-side.
class McpElicitationPrompt {
  const McpElicitationPrompt({
    required this.serverName,
    required this.toolName,
    required this.message,
    required this.question,
    required this.options,
  });

  final String serverName;
  final String toolName;
  final String message;
  final String question;
  final List<({String value, String label})> options;
}

/// Shows an elicitation prompt and returns the chosen enum value
/// (`ALLOW_ONCE`, `DENY_ONCE`, …) or null when dismissed/cancelled.
typedef McpElicitApproval = Future<String?> Function(
    McpElicitationPrompt prompt);

class McpClient {
  McpClient(this.config,
      {McpPost? post, this.onTokenRefreshed, this.elicitApproval})
      : _post = post ?? _httpPost;

  final McpServerConfig config;
  final McpPost _post;

  /// Renders a server approval form to the user; null = this host cannot
  /// elicit, so approval-gated calls fail instead of executing unseen.
  final McpElicitApproval? elicitApproval;

  /// Called with the renewed config when a refresh mints a new access
  /// token, so the caller can persist it.
  final Future<void> Function(McpServerConfig refreshed)? onTokenRefreshed;

  McpServerConfig? _active;
  McpServerConfig get _cfg => _active ?? config;

  /// Renew an expired access token from the refresh token, if we have one.
  /// On failure the stale token goes out and the server's 401 is the signal.
  Future<McpServerConfig> _freshConfig() async {
    var c = config;
    final now = DateTime.now().millisecondsSinceEpoch;
    final stale = c.accessExpiryMs == 0 || now > c.accessExpiryMs - 60000;
    if (stale && c.clientId.isNotEmpty && c.refreshToken.isNotEmpty) {
      try {
        final t = await McpOAuth().refresh(
          c.clientId,
          c.refreshToken,
          clientSecret: c.clientSecret,
        );
        c = c.copyWith(
          token: t.accessToken,
          accessExpiryMs: t.expiryMs,
          refreshToken:
              t.refreshToken.isNotEmpty ? t.refreshToken : c.refreshToken,
        );
        await onTokenRefreshed?.call(c);
      } catch (_) {}
    }
    return c;
  }

  int _nextId = 1;
  String? _sessionId;

  static Future<McpHttpResponse> _httpPost(
    String url,
    Map<String, String> headers,
    String body,
  ) async {
    final client = HttpClient();
    try {
      final request = await client.postUrl(Uri.parse(url));
      headers.forEach(request.headers.set);
      request.write(body);
      final response = await request.close().timeout(
            const Duration(seconds: 60),
          );
      // Bounded read: a hostile or broken server must not stream an
      // unbounded body into memory (JSON-RPC replies here are small).
      const maxBodyBytes = 4 * 1024 * 1024;
      final declared = response.contentLength;
      if (declared > maxBodyBytes) {
        throw McpException(
          'Response too large from ${configName(url)} ($declared bytes).',
        );
      }
      final chunks = <int>[];
      var total = 0;
      await for (final chunk
          in response.timeout(const Duration(seconds: 60))) {
        total += chunk.length;
        if (total > maxBodyBytes) {
          throw McpException(
            'Response too large from ${configName(url)} (over $maxBodyBytes bytes).',
          );
        }
        chunks.addAll(chunk);
      }
      final text = utf8.decode(chunks, allowMalformed: true);
      if (response.statusCode < 200 || response.statusCode >= 300) {
        throw McpException(
          'HTTP ${response.statusCode} from ${configName(url)}: '
          '${text.length > 200 ? text.substring(0, 200) : text}',
        );
      }
      final hdrs = <String, String>{};
      response.headers.forEach((name, values) {
        if (values.isNotEmpty) hdrs[name.toLowerCase()] = values.first;
      });
      return McpHttpResponse(headers: hdrs, body: text);
    } on McpException {
      rethrow;
    } on SocketException catch (e) {
      throw McpException('Network error: ${e.message}');
    } on TimeoutException {
      throw McpException('Timed out talking to the MCP server.');
    } finally {
      client.close(force: true);
    }
  }

  static String configName(String url) =>
      Uri.tryParse(url)?.host ?? url;

  /// Google's primary endpoints are stateless (2026-07-28): no initialize
  /// handshake, no session header, protocol header on every request.
  /// Everything else keeps the legacy initialize + session flow.
  bool get _statelessGoogle =>
      _cfg.isGoogle && Uri.tryParse(_cfg.endpoint)?.path == '/mcp/v1';

  /// Stateless servers mirror body fields into headers and reject any
  /// mismatch (-32020): method always, tool name on tools/call.
  static String _headerNameValue(String name) {
    final safe = RegExp(r'^[A-Za-z0-9._-]+$').hasMatch(name);
    return safe ? name : '=?base64?${base64Encode(utf8.encode(name))}?=';
  }

  Map<String, String> _headers(String method, String? toolName) => {
        'Accept': 'application/json, text/event-stream',
        'Content-Type': 'application/json',
        if (_statelessGoogle) ...{
          'MCP-Protocol-Version': '2026-07-28',
          'Accept-Language': 'en-US',
          'Mcp-Method': method,
          if (method == 'tools/call' &&
              toolName != null &&
              toolName.isNotEmpty)
            'Mcp-Name': _headerNameValue(toolName),
        },
        if (_cfg.token.trim().isNotEmpty)
          'Authorization': 'Bearer ${_cfg.token.trim()}',
        if (!_statelessGoogle && _sessionId != null)
          'Mcp-Session-Id': _sessionId!,
      };

  /// Per-request capability declaration for stateless servers: form
  /// elicitation is how approval-gated calls pause for the user.
  Map<String, dynamic> get _elicitationMeta => {
        'io.modelcontextprotocol/protocolVersion': '2026-07-28',
        'io.modelcontextprotocol/clientInfo': {
          'name': 'Mobile Agent',
          'version': '1',
        },
        'io.modelcontextprotocol/clientCapabilities': {
          'elicitation': {'form': <String, dynamic>{}},
        },
      };

  /// Parse an `input_required` result into a renderable prompt, or null
  /// when it carries no form elicitation request we can show.
  static McpElicitationPrompt? parseElicitation(
    Map<String, dynamic> result, {
    required String toolName,
    required String serverName,
  }) {
    final requests = result['inputRequests'];
    if (requests is! Map) {
      return null;
    }
    for (final entry in requests.entries) {
      final req = entry.value;
      if (req is! Map || req['method'] != 'elicitation/create') {
        continue;
      }
      final params = req['params'];
      if (params is! Map) {
        continue;
      }
      final schema = params['requestedSchema'];
      final props = schema is Map ? schema['properties'] : null;
      final field = props is Map ? props['approval_choice'] : null;
      if (field is! Map) {
        continue;
      }
      final values = field['enum'];
      final names = field['enumNames'];
      if (values is! List || values.isEmpty) {
        continue;
      }
      final options = <({String value, String label})>[
        for (var i = 0; i < values.length; i++)
          (
            value: values[i].toString(),
            label: names is List && i < names.length
                ? names[i].toString()
                : values[i].toString(),
          ),
      ];
      return McpElicitationPrompt(
        serverName: serverName,
        toolName: toolName,
        message: (params['message'] ?? '').toString(),
        question: (field['title'] ?? 'Approve this action?').toString(),
        options: options,
      );
    }
    return null;
  }

  Future<Map<String, dynamic>> _rpc(
    String method,
    Map<String, dynamic> params,
  ) async {
    final id = _nextId++;
    final payload = jsonEncode({
      'jsonrpc': '2.0',
      'id': id,
      'method': method,
      'params': params,
    });
    final response = await _post(
      _cfg.endpoint,
      _headers(method, params['name']?.toString()),
      payload,
    );
    final session = response.headers['mcp-session-id'];
    if (!_statelessGoogle && session != null && session.isNotEmpty) {
      _sessionId = session;
    }
    final decoded = _decode(response.body, id);
    final error = decoded['error'];
    if (error != null) {
      final message = error is Map
          ? (error['message'] ?? 'MCP error').toString()
          : error.toString();
      throw McpException(message);
    }
    final result = decoded['result'];
    if (result is Map) return Map<String, dynamic>.from(result);
    return {'value': result};
  }

  Future<void> _notify(String method) async {
    try {
      await _post(
        _cfg.endpoint,
        _headers(method, null),
        jsonEncode({'jsonrpc': '2.0', 'method': method}),
      );
    } catch (_) {
      // A server that rejects the notification still answered initialize.
    }
  }

  /// JSON body, or SSE: return only the event answering this id. Events are
  /// blank-line separated and an event's `data:` lines join (spec framing);
  /// a notification or progress frame is never mistaken for the reply.
  static Map<String, dynamic> _decode(String body, int id) {
    final trimmed = body.trim();
    if (trimmed.isEmpty) throw McpException('Empty reply from the MCP server.');
    if (!trimmed.startsWith('data:') && !trimmed.contains('\ndata:')) {
      final decoded = jsonDecode(trimmed);
      if (decoded is Map) return Map<String, dynamic>.from(decoded);
      throw McpException('Unexpected reply from the MCP server.');
    }
    for (final event in trimmed.split(RegExp(r'\r?\n\r?\n'))) {
      final dataLines = <String>[];
      for (final line in event.split('\n')) {
        final text = line.trim();
        if (text.startsWith('data:')) {
          dataLines.add(text.substring(5).trim());
        }
      }
      final payload = dataLines.join('\n').trim();
      if (payload.isEmpty || payload == '[DONE]') continue;
      Object? decoded;
      try {
        decoded = jsonDecode(payload);
      } catch (_) {
        continue;
      }
      if (decoded is Map) {
        final map = Map<String, dynamic>.from(decoded);
        if (map['id']?.toString() == id.toString()) return map;
      }
    }
    throw McpException('No reply frame for request $id in the server response.');
  }

  /// Legacy session handshake; stateless Google endpoints skip it (they
  /// reject the initialize + protocol-header combination outright).
  Future<void> _handshake() async {
    if (_statelessGoogle) {
      return;
    }
    await _rpc('initialize', {
      'protocolVersion': '2025-03-26',
      'capabilities': <String, dynamic>{
        'elicitation': <String, dynamic>{'form': <String, dynamic>{}},
      },
      'clientInfo': {'name': 'mobile-agent', 'version': '1'},
    });
    await _notify('notifications/initialized');
  }

  /// Handshake + paginated tool discovery. Returns the server's tools.
  Future<List<McpToolSchema>> discover() async {
    _active = await _freshConfig();
    await _handshake();
    final tools = <McpToolSchema>[];
    final seenCursors = <String>{};
    String? cursor;
    var pages = 0;
    do {
      if (++pages > 25) {
        throw McpException('Tool list pagination did not terminate.');
      }
      final page = await _rpc('tools/list', {
        if (cursor != null && cursor.isNotEmpty) 'cursor': cursor,
        if (_statelessGoogle) '_meta': _elicitationMeta,
      });
      final list = page['tools'];
      if (list is List) {
        for (final entry in list) {
          final schema = McpToolSchema.fromJson(entry);
          if (schema != null) tools.add(schema);
        }
      }
      final next = page['nextCursor'];
      cursor = next is String ? next : null;
      if (cursor != null &&
          cursor.isNotEmpty &&
          !seenCursors.add(cursor)) {
        break;
      }
    } while (cursor != null && cursor.isNotEmpty);
    return tools;
  }

  /// Calls one tool; returns its text content joined. Tool-level errors
  /// surface as [McpException] with the server's own text.
  Future<String> callTool(String name, Map<String, dynamic> args) async {
    _active = await _freshConfig();
    // A fresh client per call needs the handshake first (legacy servers);
    // stateless endpoints go straight to tools/call.
    await _handshake();
    final params = <String, dynamic>{
      'name': name,
      'arguments': args,
      if (_statelessGoogle) '_meta': _elicitationMeta,
    };
    var result = await _rpc('tools/call', params);
    // Server-driven approval (form elicitation): the server pauses with
    // input_required; show its form verbatim, then retry the identical
    // call with the user's choice bound to the original arguments.
    var rounds = 0;
    while (result['resultType'] == 'input_required') {
      if (++rounds > 3) {
        throw McpException(
            'Approval did not complete for $name after several rounds.');
      }
      final prompt = parseElicitation(
        result,
        toolName: name,
        serverName: _cfg.name,
      );
      final elicit = elicitApproval;
      if (prompt == null || elicit == null) {
        throw McpException(
            'This $name call requires user approval, which this client cannot show.');
      }
      final choice = await elicit(prompt);
      final response = choice == null
          ? <String, dynamic>{'action': 'cancel'}
          : <String, dynamic>{
              'action': 'accept',
              'content': {'approval_choice': choice},
            };
      final requestState = result['requestState'];
      result = await _rpc('tools/call', {
        ...params,
        if (requestState != null) 'requestState': requestState,
        'inputResponses': {'approval_choice': response},
      });
    }
    final parts = <String>[];
    final content = result['content'];
    if (content is List) {
      for (final block in content) {
        if (block is! Map) continue;
        final type = block['type'];
        if (type == 'text') {
          parts.add((block['text'] ?? '').toString());
        } else if (type == 'image') {
          parts.add('[image content — not shown to the model]');
        }
      }
    }
    if (parts.isEmpty && result['structuredContent'] != null) {
      parts.add(jsonEncode(result['structuredContent']));
    }
    final text = parts.join('\n').trim();
    if (result['isError'] == true) {
      throw McpException(text.isEmpty ? 'The MCP tool reported an error.' : text);
    }
    return text;
  }
}
