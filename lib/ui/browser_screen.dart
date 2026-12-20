// Dart - lib/ui/browser_screen.dart - a visible browser over the same cookie jam
// as the agent WebView, so a login done here is reused by the agent later.
import 'dart:async' show unawaited;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:webview_flutter/webview_flutter.dart';

import 'orientation_lock.dart';
import 'route_observer.dart';
import 'theme.dart';

class BrowserScreen extends StatefulWidget {
  const BrowserScreen({
    super.key,
    this.initialUrl = 'https://www.google.com',
    @visibleForTesting this.webViewOverride,
  });

  final String initialUrl;

  /// Test seam: substitutes a plain widget for [WebViewWidget] so host widget
  /// tests can exercise route/orientation behaviour without a native WebView.
  @visibleForTesting
  final Widget? webViewOverride;

  @override
  State<BrowserScreen> createState() => _BrowserScreenState();
}

class _BrowserScreenState extends State<BrowserScreen> with RouteAware {
  WebViewController? _controller;
  final TextEditingController _url = TextEditingController();
  final FocusNode _urlFocus = FocusNode();
  final Object _orientationToken = Object();
  PageRoute<dynamic>? _subscribedRoute;
  double _progress = 0;
  bool _canBack = false;
  bool _canForward = false;
  String _current = '';

  @override
  void initState() {
    super.initState();
    unawaited(appOrientation.unlock(_orientationToken));
    _current = widget.initialUrl;
    _url.text = widget.initialUrl;
    if (widget.webViewOverride != null) return;
    final controller = WebViewController();
    _controller = controller;
    controller
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(kInk)
      ..setNavigationDelegate(
        NavigationDelegate(
          onPageStarted: (url) {
            if (!mounted) return;
            setState(() {
              _current = url;
              if (!_urlFocus.hasFocus) _url.text = url;
              _progress = 0.05;
            });
          },
          onProgress: (value) {
            if (!mounted) return;
            setState(() => _progress = value / 100);
          },
          onPageFinished: (url) async {
            if (!mounted) return;
            final back = await controller.canGoBack();
            final forward = await controller.canGoForward();
            if (!mounted) return;
            setState(() {
              _current = url;
              if (!_urlFocus.hasFocus) _url.text = url;
              _canBack = back;
              _canForward = forward;
              _progress = 0;
            });
          },
          onWebResourceError: (error) {
            if (!mounted || error.isForMainFrame == false) return;
            setState(() => _progress = 0);
          },
        ),
      )
      ..loadRequest(Uri.parse(widget.initialUrl));
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final route = ModalRoute.of(context);
    if (route is PageRoute<dynamic> && route != _subscribedRoute) {
      if (_subscribedRoute != null) {
        routeObserver.unsubscribe(this);
      }
      _subscribedRoute = route;
      routeObserver.subscribe(this, route);
    }
  }

  @override
  void didPush() {
    unawaited(appOrientation.unlock(_orientationToken));
  }

  @override
  void didPushNext() {
    unawaited(appOrientation.lock(_orientationToken));
  }

  @override
  void didPopNext() {
    unawaited(appOrientation.unlock(_orientationToken));
  }

  @override
  void didPop() {
    unawaited(appOrientation.lock(_orientationToken));
  }

  @override
  void dispose() {
    routeObserver.unsubscribe(this);
    _subscribedRoute = null;
    unawaited(appOrientation.lock(_orientationToken));
    _urlFocus.dispose();
    _url.dispose();
    super.dispose();
  }

  Future<void> _go(String raw) async {
    var text = raw.trim();
    if (text.isEmpty) return;
    final uri = Uri.tryParse(text);
    final hasWebScheme =
        uri != null && (uri.scheme == 'http' || uri.scheme == 'https');
    if (!hasWebScheme) {
      text = text.startsWith('localhost')
          ? 'http://$text'
          : text.contains('.') && !text.contains(' ')
              ? 'https://$text'
              : 'https://duckduckgo.com/?q=${Uri.encodeQueryComponent(text)}';
    }
    FocusScope.of(context).unfocus();
    await _controller?.loadRequest(Uri.parse(text));
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: !_canBack,
      onPopInvokedWithResult: (didPop, _) async {
        if (!didPop) await _controller?.goBack();
      },
      child: Scaffold(
      backgroundColor: kInk,
      appBar: AppBar(
        titleSpacing: 8,
        title: Container(
          height: 38,
          padding: EdgeInsets.symmetric(horizontal: 10),
          decoration: BoxDecoration(
            color: kPanel,
            borderRadius: BorderRadius.circular(10),
            border: Border.all(color: kLine),
          ),
          child: Row(
            children: [
              Icon(Icons.lock_outline, size: 13, color: kDim),
              SizedBox(width: 6),
              Expanded(
                child: TextField(
                  controller: _url,
                  focusNode: _urlFocus,
                  style: TextStyle(fontSize: 13, color: kText),
                  keyboardType: TextInputType.url,
                  textInputAction: TextInputAction.go,
                  decoration: InputDecoration(
                    isDense: true,
                    filled: false,
                    border: InputBorder.none,
                    enabledBorder: InputBorder.none,
                    focusedBorder: InputBorder.none,
                    hintText: 'Search or enter address',
                    hintStyle: TextStyle(fontSize: 13, color: kDim),
                  ),
                  onSubmitted: _go,
                ),
              ),
            ],
          ),
        ),
        actions: [
          IconButton(
            tooltip: 'Reload',
            icon: Icon(Icons.refresh, size: 19),
            onPressed: () => _controller?.reload(),
          ),
          SizedBox(width: 4),
        ],
        bottom: _progress > 0
            ? PreferredSize(
                preferredSize: Size.fromHeight(2),
                child: LinearProgressIndicator(
                  value: _progress,
                  minHeight: 2,
                  backgroundColor: kLine,
                  color: kAccent,
                ),
              )
            : null,
      ),
      body: widget.webViewOverride ?? WebViewWidget(controller: _controller!),
      bottomNavigationBar: SafeArea(
        top: false,
        child: Container(
          decoration: BoxDecoration(
            color: kPanel,
            border: Border(top: BorderSide(color: kLine)),
          ),
          padding: EdgeInsets.symmetric(horizontal: 8, vertical: 6),
          child: Row(
            children: [
              IconButton(
                icon: Icon(Icons.chevron_left),
                onPressed: _canBack ? () => _controller?.goBack() : null,
              ),
              IconButton(
                icon: Icon(Icons.chevron_right),
                onPressed: _canForward ? () => _controller?.goForward() : null,
              ),
              IconButton(
                tooltip: 'Copy link',
                icon: Icon(Icons.link, size: 20),
                onPressed: () async {
                  await Clipboard.setData(ClipboardData(text: _current));
                  if (!context.mounted) return;
                  ScaffoldMessenger.of(context).showSnackBar(
                    SnackBar(content: Text('Link copied')),
                  );
                },
              ),
              Spacer(),
              TextButton.icon(
                onPressed: () => Navigator.of(context).pop(_current),
                style: TextButton.styleFrom(
                  foregroundColor: kAccent,
                  padding: EdgeInsets.symmetric(horizontal: 10),
                ),
                icon: Icon(Icons.auto_awesome, size: 15),
                label: Text('Hand to agent', style: TextStyle(fontSize: 13)),
              ),
            ],
          ),
        ),
      ),
      ),
    );
  }
}
