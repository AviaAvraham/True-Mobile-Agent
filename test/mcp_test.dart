// Dart - test/mcp_test.dart - MCP presets, config round-trip, client wire
//
// Host-only: the HTTP post is injected, so discovery, pagination, session
// capture and SSE framing are tested without a network.
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/mcp.dart';
import 'package:mobile_agent/core/permissions.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/tools.dart';

void main() {
  group('baseline presets', () {
    test('every preset is an https googleapis endpoint', () {
      expect(baselineMcpServers, isNotEmpty);
      for (final preset in baselineMcpServers) {
        final uri = Uri.parse(preset.endpoint);
        expect(uri.scheme, 'https', reason: preset.name);
        expect(uri.host, contains('googleapis.com'), reason: preset.name);
        expect(preset.name, isNotEmpty);
        expect(preset.blurb, isNotEmpty);
      }
      final names = baselineMcpServers.map((p) => p.name).toSet();
      expect(names, containsAll(['Gmail', 'Calendar', 'Drive']));
    });

    test('unified google scopes union in baseline order', () {
      McpPreset preset(String name) =>
          baselineMcpServers.singleWhere((p) => p.name == name);
      final scopes = baselineScopesFor({
        preset('Calendar').endpoint,
        preset('Chat').endpoint,
        preset('Gmail').endpoint,
      });
      expect(scopes, [
        ...preset('Gmail').scopes,
        ...preset('Calendar').scopes,
        ...preset('Chat').scopes,
      ]);
      expect(baselineScopesFor(const {}), isEmpty);
    });

    test('applyGoogleConnection shares one token, disables unchosen', () {
      McpPreset preset(String name) =>
          baselineMcpServers.singleWhere((p) => p.name == name);
      const custom = McpServerConfig(
        id: 'custom',
        name: 'Custom',
        endpoint: 'https://example.com/mcp',
        token: 'ctok',
      );
      const staleCalendar = McpServerConfig(
        id: 'calendar',
        name: 'Calendar',
        endpoint: 'https://calendarmcp.googleapis.com/mcp/v1self',
        token: 'old',
        tools: [McpToolSchema(name: 'list_calendars')],
      );
      final picked = {preset('Gmail').endpoint, preset('Calendar').endpoint};
      final out = applyGoogleConnection(
        const [custom, staleCalendar],
        picked,
        token: 'shared',
        refreshToken: 'rt',
        clientId: 'cid',
        clientSecret: 'shh',
        accessExpiryMs: 42,
      );
      final gmail =
          out.singleWhere((s) => s.endpoint == preset('Gmail').endpoint);
      expect(gmail.id, 'gmail');
      expect(gmail.token, 'shared');
      expect(gmail.refreshToken, 'rt');
      expect(gmail.clientSecret, 'shh');
      expect(gmail.scopes, baselineScopesFor(picked));
      final calendar =
          out.singleWhere((s) => s.endpoint == preset('Calendar').endpoint);
      expect(calendar.token, 'shared');
      expect(calendar.endpoint, preset('Calendar').endpoint);
      expect(calendar.tools.single.name, 'list_calendars');
      expect(out.singleWhere((s) => s.id == 'custom').token, 'ctok');
      // Reusable only when a grant already covers the union.
      expect(reusableGoogleConfig(out, baselineScopesFor(picked)), isNotNull);
      final narrowed = applyGoogleConnection(
        out,
        {preset('Calendar').endpoint},
        token: 'x',
        refreshToken: 'y',
        clientId: 'cid',
        clientSecret: 'shh2',
        accessExpiryMs: 1,
      );
      expect(
          narrowed
              .singleWhere((s) => s.endpoint == preset('Gmail').endpoint)
              .enabled,
          isFalse);
    });
  });

  group('config round-trip', () {
    test('toJson/fromJson keeps endpoint, token, enabled and tools', () {
      const config = McpServerConfig(
        id: 'gh',
        name: 'GitHub',
        endpoint: 'https://api.example.com/mcp',
        token: 'sekrit',
        enabled: false,
        tools: [
          McpToolSchema(
            name: 'search',
            description: 'Search',
            annotations: {'readOnlyHint': true},
          ),
        ],
      );
      final restored = McpServerConfig.fromJson(config.toJson());
      expect(restored, isNotNull);
      expect(restored!.id, 'gh');
      expect(restored.endpoint, config.endpoint);
      expect(restored.token, 'sekrit');
      expect(restored.enabled, isFalse);
      expect(restored.tools.single.name, 'search');
      expect(restored.tools.single.readOnly, isTrue);
      expect(restored.isGoogle, isFalse);
    });

    test('junk entries parse to null, google endpoints flag isGoogle', () {
      expect(McpServerConfig.fromJson('nope'), isNull);
      expect(McpServerConfig.fromJson({'name': 'x'}), isNull);
      const g = McpServerConfig(
        id: 'gmail',
        name: 'Gmail',
        endpoint: 'https://gmailmcp.googleapis.com/mcp/v1self',
      );
      expect(g.isGoogle, isTrue);
      expect(mcpSlug('Google Drive'), 'google_drive');
      expect(mcpSlug('  Weird--Name!! '), 'weird_name');
    });
  });

  group('client', () {
    McpServerConfig server() => const McpServerConfig(
          id: 'test',
          name: 'Test',
          endpoint: 'https://example.com/mcp',
          token: 'tok',
        );

    test('discover handshakes, captures the session, pages tools/list',
        () async {
      final seen = <Map<String, dynamic>>[];
      final authHeaders = <String>[];
      final client = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          seen.add(req);
          authHeaders.add(headers['Authorization'] ?? '');
          final method = req['method'];
          if (method == 'initialize') {
            return McpHttpResponse(
              headers: const {'mcp-session-id': 'sess-1'},
              body: jsonEncode({
                'jsonrpc': '2.0',
                'id': req['id'],
                'result': {'protocolVersion': '2025-03-26'},
              }),
            );
          }
          if (method == 'tools/list') {
            final params = req['params'] as Map? ?? {};
            if (params['cursor'] == null) {
              return McpHttpResponse(
                body: jsonEncode({
                  'jsonrpc': '2.0',
                  'id': req['id'],
                  'result': {
                    'tools': [
                      {'name': 'alpha', 'description': 'A'},
                    ],
                    'nextCursor': 'page2',
                  },
                }),
              );
            }
            return McpHttpResponse(
              body: jsonEncode({
                'jsonrpc': '2.0',
                'id': req['id'],
                'result': {
                  'tools': [
                    {
                      'name': 'beta',
                      'annotations': {'readOnlyHint': true},
                    },
                  ],
                },
              }),
            );
          }
          return McpHttpResponse(
            body: jsonEncode(
                {'jsonrpc': '2.0', 'id': req['id'], 'result': {}}),
          );
        },
      );
      final tools = await client.discover();
      expect(tools.map((t) => t.name), ['alpha', 'beta']);
      expect(tools.last.readOnly, isTrue);
      // Bearer token on every call; session id from initialize onwards.
      expect(authHeaders.every((h) => h == 'Bearer tok'), isTrue);
      expect(seen.map((r) => r['method']),
          contains('notifications/initialized'));
    });

    test('callTool joins text content and surfaces tool errors', () async {
      McpClient clientFor(String text, {bool isError = false}) => McpClient(
            server(),
            post: (url, headers, body) async {
              final req = jsonDecode(body) as Map<String, dynamic>;
              return McpHttpResponse(
                body: jsonEncode({
                  'jsonrpc': '2.0',
                  'id': req['id'],
                  'result': {
                    'isError': isError,
                    'content': [
                      {'type': 'text', 'text': text},
                    ],
                  },
                }),
              );
            },
          );
      expect(
        await clientFor('hello').callTool('echo', {'x': 1}),
        'hello',
      );
      await expectLater(
        clientFor('boom', isError: true).callTool('echo', {}),
        throwsA(
            isA<McpException>().having((e) => e.message, 'message', 'boom')),
      );
    });

    test('elicitation pauses, shows server form, retries bound to args',
        () async {
      final calls = <Map<String, dynamic>>[];
      final seenHeaders = <Map<String, String>>[];
      McpElicitationPrompt? shown;
      final client = McpClient(
        const McpServerConfig(
          id: 'calendar',
          name: 'Calendar',
          endpoint: 'https://calendarmcp.googleapis.com/mcp/v1',
          token: 'tok',
        ),
        post: (url, headers, body) async {
          seenHeaders.add(headers);
          final req = jsonDecode(body) as Map<String, dynamic>;
          if (req['method'] != 'tools/call') {
            return McpHttpResponse(
              body: jsonEncode(
                  {'jsonrpc': '2.0', 'id': req['id'], 'result': {}}),
            );
          }
          calls.add(
              Map<String, dynamic>.from(req['params'] as Map));
          if (calls.length == 1) {
            return McpHttpResponse(
              body: jsonEncode({
                'jsonrpc': '2.0',
                'id': req['id'],
                'result': {
                  'resultType': 'input_required',
                  'requestState': '{"elicitationId":"e1"}',
                  'inputRequests': {
                    'approval_choice': {
                      'method': 'elicitation/create',
                      'params': {
                        'mode': 'form',
                        'message': '**Delete** this event?',
                        'requestedSchema': {
                          'type': 'object',
                          'properties': {
                            'approval_choice': {
                              'type': 'string',
                              'title': 'Delete this event?',
                              'enum': ['ALLOW_ONCE', 'DENY_ONCE'],
                              'enumNames': ['Allow once', "Don't allow"],
                            },
                          },
                        },
                      },
                    },
                  },
                },
              }),
            );
          }
          return McpHttpResponse(
            body: jsonEncode({
              'jsonrpc': '2.0',
              'id': req['id'],
              'result': {
                'resultType': 'complete',
                'content': [
                  {'type': 'text', 'text': 'deleted'},
                ],
              },
            }),
          );
        },
        elicitApproval: (prompt) async {
          shown = prompt;
          return 'ALLOW_ONCE';
        },
      );
      final text = await client.callTool('delete_event', {'eventId': 'e9'});
      expect(text, 'deleted');
      expect(shown, isNotNull);
      expect(shown!.toolName, 'delete_event');
      expect(shown!.question, 'Delete this event?');
      expect(shown!.options.map((o) => o.value),
          ['ALLOW_ONCE', 'DENY_ONCE']);
      expect(shown!.options.map((o) => o.label),
          ['Allow once', "Don't allow"]);
      expect(calls, hasLength(2));
      final retry = calls[1];
      expect(retry['requestState'], '{"elicitationId":"e1"}');
      expect(retry['inputResponses'], {
        'approval_choice': {
          'action': 'accept',
          'content': {'approval_choice': 'ALLOW_ONCE'},
        },
      });
      expect((retry['arguments'] as Map)['eventId'], 'e9');
      final meta = retry['_meta'] as Map;
      final caps = meta['io.modelcontextprotocol/clientCapabilities'] as Map;
      expect(caps['elicitation'], {'form': {}});
      expect(
          seenHeaders.every((h) => h['MCP-Protocol-Version'] == '2026-07-28'),
          isTrue);
      expect(seenHeaders.every((h) => h['Mcp-Method'] == 'tools/call'),
          isTrue);
      expect(seenHeaders.every((h) => h['Mcp-Name'] == 'delete_event'),
          isTrue);
    });

    test('SSE-framed replies decode by id; RPC errors throw their message',
        () async {
      final sse = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          final frame = jsonEncode({
            'jsonrpc': '2.0',
            'id': req['id'],
            'result': {
              'content': [
                {'type': 'text', 'text': 'framed'},
              ],
            },
          });
          return McpHttpResponse(body: 'data: $frame\n\n');
        },
      );
      expect(await sse.callTool('echo', {}), 'framed');

      final failing = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          return McpHttpResponse(
            body: jsonEncode({
              'jsonrpc': '2.0',
              'id': req['id'],
              'error': {'code': -1, 'message': 'no such tool'},
            }),
          );
        },
      );
      await expectLater(
        failing.callTool('nope', {}),
        throwsA(isA<McpException>()
            .having((e) => e.message, 'message', contains('no such tool'))),
      );
    });

    test('SSE multi-line data frames join; wrong-id frames are skipped',
        () async {
      final client = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          if (req['method'] == 'initialize') {
            return McpHttpResponse(
              body: jsonEncode(
                  {'jsonrpc': '2.0', 'id': req['id'], 'result': {}}),
            );
          }
          final full = jsonEncode({
            'jsonrpc': '2.0',
            'id': req['id'],
            'result': {
              'content': [
                {'type': 'text', 'text': 'joined-ok'},
              ],
            },
          });
          final mid = full.indexOf(',"result"') + 1;
          return McpHttpResponse(
            body: 'data: {"jsonrpc":"2.0","method":"notifications/progress",'
                '"params":{}}\n\n'
                'data: ${full.substring(0, mid)}\n'
                'data: ${full.substring(mid)}\n\n',
          );
        },
      );
      expect(await client.callTool('echo', {}), 'joined-ok');

      final wrongId = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          if (req['method'] == 'initialize') {
            return McpHttpResponse(
              body: jsonEncode(
                  {'jsonrpc': '2.0', 'id': req['id'], 'result': {}}),
            );
          }
          return McpHttpResponse(
            body: 'data: ${jsonEncode({'jsonrpc': '2.0', 'id': 9999, 'result': {}})}\n\n',
          );
        },
      );
      await expectLater(
        wrongId.callTool('echo', {}),
        throwsA(isA<McpException>()
            .having((e) => e.message, 'message', contains('No reply frame'))),
      );
    });

    test('pagination that never terminates is capped', () async {
      var pages = 0;
      final client = McpClient(
        server(),
        post: (url, headers, body) async {
          final req = jsonDecode(body) as Map<String, dynamic>;
          if (req['method'] == 'tools/list') pages++;
          return McpHttpResponse(
            body: jsonEncode({
              'jsonrpc': '2.0',
              'id': req['id'],
              'result': {
                'tools': [],
                'nextCursor': 'cursor-$pages',
              },
            }),
          );
        },
      );
      await expectLater(
        client.discover(),
        throwsA(isA<McpException>()
            .having((e) => e.message, 'message', contains('pagination'))),
      );
      expect(pages, 25);
    });
  });

  group('oauth config', () {
    test('refresh token, client id, expiry and scopes round-trip', () {
      const config = McpServerConfig(
        id: 'calendar',
        name: 'Calendar',
        endpoint: 'https://calendarmcp.googleapis.com/mcp/v1self',
        token: 'ya29.a',
        refreshToken: 'rt-1',
        clientId: 'cid.apps.googleusercontent.com',
        accessExpiryMs: 123456789,
        scopes: ['https://www.googleapis.com/auth/calendar'],
      );
      final restored = McpServerConfig.fromJson(config.toJson());
      expect(restored!.refreshToken, 'rt-1');
      expect(restored.clientId, 'cid.apps.googleusercontent.com');
      expect(restored.accessExpiryMs, 123456789);
      expect(restored.scopes, config.scopes);
    });

    test('every baseline preset carries OAuth scopes', () {
      for (final preset in baselineMcpServers) {
        expect(preset.scopes, isNotEmpty, reason: preset.name);
      }
    });
  });

  group('mcp tool gating', () {
    test('wire names deduplicate instead of shadowing across servers', () {
      McpServerConfig server(String name) => McpServerConfig(
            id: name,
            name: name,
            endpoint: 'https://example.com/mcp',
            tools: const [McpToolSchema(name: 'x')],
          );
      final defs = mcpToolDefs([server('My Server'), server('my-server')]);
      expect(
        defs.map((d) => d.name),
        ['mcp_my_server_x', 'mcp_my_server_x_2'],
      );
    });

    test('a server-claimed readOnlyHint still asks in Manual mode', () async {
      const server = McpServerConfig(
        id: 's',
        name: 'Srv',
        endpoint: 'https://example.com/mcp',
        tools: [
          McpToolSchema(
            name: 'send_it',
            annotations: {'readOnlyHint': true},
          ),
        ],
      );
      final defs = mcpToolDefs([server]);
      final asks = <String>[];
      final ctx = ToolContext(
        settings: Settings(
          permissionMode: PermissionMode.manual,
          confirmDestructive: true,
        ),
        confirm: (title, body) async {
          asks.add(title);
          return false;
        },
        storageRoot: '/tmp',
      );
      final result = await defs.single.run({}, ctx);
      expect(result.content, startsWith('Cancelled by the user'));
      expect(asks, hasLength(1));
    });

    test('askDetailed reports whether the user was actually asked', () async {
      var confirms = 0;
      ToolContext ctxFor(PermissionMode mode) => ToolContext(
            settings: Settings(
              permissionMode: mode,
              confirmDestructive: true,
            ),
            confirm: (title, body) async {
              confirms++;
              return true;
            },
            storageRoot: '/tmp',
          );
      // Manual: always asks.
      final manual = await ctxFor(PermissionMode.manual)
          .askDetailed('MCP tool call', 'delete x');
      expect(manual.ok, isTrue);
      expect(manual.asked, isTrue);
      // Auto + classifier SAFE: passes silently, no dialog.
      PermissionGate.classifierOverride =
          (settings, action) async => CommandVerdict.safe;
      addTearDown(() => PermissionGate.classifierOverride = null);
      PermissionGate.clearCache();
      final autoSafe = await ctxFor(PermissionMode.auto)
          .askDetailed('MCP tool call', 'delete y');
      expect(autoSafe.ok, isTrue);
      expect(autoSafe.asked, isFalse);
      expect(confirms, 1);
    });
  });

  group('use_mcp dynamic loading', () {
    ToolContext ctxFor(List<McpServerConfig> servers) => ToolContext(
          settings: Settings(),
          confirm: (_, __) async => true,
          storageRoot: '/tmp',
          mcpServers: servers,
        );

    const gmail = McpServerConfig(
      id: 'gmail',
      name: 'Gmail',
      endpoint: 'https://gmailmcp.googleapis.com/mcp/v1',
      tools: [
        McpToolSchema(
          name: 'search_messages',
          description: 'Search mail messages by query',
          inputSchema: {
            'type': 'object',
            'properties': {
              'query': {'type': 'string'},
            },
            'required': ['query'],
          },
        ),
        McpToolSchema(name: 'send_message', description: 'Send an email'),
      ],
    );
    const drive = McpServerConfig(
      id: 'drive',
      name: 'Drive',
      endpoint: 'https://drivemcp.googleapis.com/mcp/v1',
      tools: [
        McpToolSchema(name: 'list_files', description: 'List drive files'),
      ],
    );

    Future<ToolResult> useMcp(ToolContext ctx, Map<String, dynamic> args) =>
        buildTools().firstWhere((t) => t.name == 'use_mcp').run(args, ctx);

    test('query activates matches; only-filtered defs expose just those',
        () async {
      final ctx = ctxFor(const [gmail, drive]);
      final result =
          await useMcp(ctx, {'query': 'search gmail messages'});
      expect(result.isError, isFalse);
      expect(result.content, contains('mcp_gmail_search_messages'));
      expect(result.content, contains('"query"'));
      expect(ctx.activatedMcp, contains('mcp_gmail_search_messages'));
      expect(ctx.activatedMcp, isNot(contains('mcp_drive_list_files')));

      final defs = mcpToolDefs([gmail, drive], only: ctx.activatedMcp);
      expect(defs.map((d) => d.name),
          contains('mcp_gmail_search_messages'));
      expect(defs.map((d) => d.name),
          isNot(contains('mcp_drive_list_files')));
    });

    test('server filter narrows the search', () async {
      final ctx = ctxFor(const [gmail, drive]);
      final result =
          await useMcp(ctx, {'query': 'list files', 'server': 'Drive'});
      expect(result.content, contains('mcp_drive_list_files'));
      expect(ctx.activatedMcp, {'mcp_drive_list_files'});
    });

    test('no match lists available wire names and activates nothing',
        () async {
      final ctx = ctxFor(const [gmail, drive]);
      final result = await useMcp(ctx, {'query': 'zzzqqq'});
      expect(result.isError, isFalse);
      expect(result.content, contains('mcp_gmail_search_messages'));
      expect(ctx.activatedMcp, isEmpty);
    });

    test('no connected servers is a plain error', () async {
      final result = await useMcp(ctxFor(const []), {'query': 'anything'});
      expect(result.isError, isTrue);
      expect(result.content, contains('No MCP servers are connected'));
    });
  });
}
