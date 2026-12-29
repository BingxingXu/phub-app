import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/proxy_page.dart';

class MemorySettings extends ProxySettings {
  String value = 'system';
  @override
  Future<String> read() async => value;
  @override
  Future<void> write(String newValue) async {
    value = newValue;
  }
}

void main() {
  test('proxy endpoints contain only scheme, hostname and port', () {
    String? parse(String value) => ProxySettings.normalize(value, socks: true);
    expect(parse(' 127.0.0.1:7890 '), 'http://127.0.0.1:7890');
    expect(parse('socks5://[::1]:1080'), 'socks5://[::1]:1080');
    expect(
      ProxySettings.normalize('socks5://localhost:1080', socks: false),
      isNull,
    );
    for (final value in [
      'host:0',
      'host:65536',
      'http://a:b@host:80',
      'foo:80/path',
      '[broken]:12',
      'file://a:10',
      'a:80?x',
      'http://bad..org:9',
    ]) {
      expect(parse(value), isNull, reason: value);
    }
  });
  testWidgets('manual value survives reopening and direct replaces it', (
    tester,
  ) async {
    final file = MemorySettings();
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () => Navigator.push(
              context,
              MaterialPageRoute(builder: (_) => ProxyPage(store: file)),
            ),
            child: const Text('open'),
          ),
        ),
      ),
    );
    Future<void> tap(String text) async {
      await tester.tap(find.text(text));
      await tester.pumpAndSettle();
    }

    await tap('open');
    await tap('手动设置');
    await tester.enterText(find.byType(TextField), 'localhost:7890');
    await tap('保存');
    expect(file.value, 'http://localhost:7890');
    await tap('open');
    expect(find.text('http://localhost:7890'), findsOneWidget);
    await tap('直接连接');
    await tap('保存');
    expect(file.value, 'direct');
    await tap('open');
    await tap('跟随系统代理');
    await tap('保存');
    expect(file.value, 'system');
  });
}
