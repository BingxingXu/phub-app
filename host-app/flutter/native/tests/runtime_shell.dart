// Isolated, signed macOS QA build. No external content, account or user data.
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/mac_runtime.dart';
import 'package:phub_desktop/host/services/session.dart';
import 'package:phub_desktop/runner.dart';

const driver = MethodChannel('phub/test/lifecycle');
const channel = MethodChannel('phub/macos-runtime/v1');

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(
    const MaterialApp(
      home: Scaffold(body: Center(child: Text('PHub 运行器验证'))),
    ),
  );
  await WidgetsBinding.instance.endOfFrame;
  final owner = Business();
  await owner.refresh();
  if (!owner.ready || owner.signedIn) {
    throw StateError('Requires isolated guest');
  }
  MacRuntime attach() =>
      MacRuntime(owner, MiniApp.values.map(Session.new).toList());
  var host = attach();
  Future<List<Map>> rows() async => (await channel.invokeListMethod<Map>(
    'snapshot',
    {'scope': owner.scope},
  ))!;
  Future<void> check(String label, Future<bool> Function() predicate) async {
    final end = Stopwatch()..start();
    while (!await predicate()) {
      if (end.elapsed.inSeconds > 18) {
        for (final row in await rows()) {
          stdout.writeln(
            "${row['entryId']} ${row['pid']} ${row['state']} firstScreen=${row['firstScreen']} bridge=${row['bridged']} error=${row['errorCode']}",
          );
        }
        throw StateError(label);
      }
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }
  }

  try {
    final entries = await host.catalog();
    for (final e in entries) {
      await host.open(e.id, 'start-${e.id}');
    }
    await check('expected seven ready tasks', () async {
      final list = await rows();
      return list.length == 7 &&
          list.every(
            (r) =>
                r['state'] == 'ready' &&
                r['bridged'] == true &&
                r['firstScreen'] == true &&
                (r['pid'] as int) > 0,
          );
    });
    final initial = await rows();
    final pids = {for (final r in initial) r['entryId']: r['pid']};
    if (pids.values.toSet().length != 7) throw StateError('shared process');
    stdout.writeln(
      'PASS seven helpers have independent processes, frames and bridges',
    );
    for (final e in entries) {
      await host.open(e.id, 'start-${e.id}');
    }
    final before = await host.snapshot();
    host.dispose();
    if (await driver.invokeMethod<bool>('closeHome') != true) {
      throw StateError('home still visible');
    }
    if (await driver.invokeMethod<bool>('reopen') != true) {
      throw StateError('home did not reopen');
    }
    host = attach();
    final after = await host.snapshot();
    if (after.length != 7 ||
        !after.every(
          (s) =>
              s.state == SessionState.ready &&
              before.any(
                (old) =>
                    old.entryId == s.entryId &&
                    old.sessionId == s.sessionId &&
                    old.generation == s.generation,
              ),
        ) ||
        !(await rows()).every((r) => pids[r['entryId']] == r['pid'])) {
      throw StateError('task identity changed');
    }
    stdout.writeln(
      'PASS detach, close home, reopen and reattach kept seven PIDs and generations',
    );
    final task = after.singleWhere((s) => s.entryId == 'phaser-stars');
    await host.focus(task);
    await host.close(task);
    await check(
      'close one',
      () async => (await host.snapshot()).any(
        (s) => s.entryId == task.entryId && s.state == SessionState.closed,
      ),
    );
    await host.open(task.entryId, 'replacement');
    await check(
      'replace',
      () async => (await rows()).any(
        (r) =>
            r['entryId'] == task.entryId &&
            r['state'] == 'ready' &&
            r['pid'] != pids[task.entryId],
      ),
    );
    try {
      await channel.invokeMethod('close', {
        'scope': owner.scope,
        'entryId': task.entryId,
        'sessionId': task.sessionId,
        'generation': task.generation,
      });
      throw StateError('stale close accepted');
    } on PlatformException catch (e) {
      if (e.code != 'stale_session') rethrow;
    }
    final finalRows = await rows();
    if (!finalRows.every(
      (r) =>
          r['state'] == 'ready' &&
          (r['entryId'] == task.entryId || r['pid'] == pids[r['entryId']]),
    )) {
      throw StateError('lost sibling');
    }
    stdout.writeln(
      'PASS focus, close, replacement and stale control rejected without affecting siblings',
    );
    stdout.writeln('QUIT_PIDS ${finalRows.map((r) => r['pid']).join(" ")}');
    await stdout.flush();
    await driver.invokeMethod('quit');
  } catch (error) {
    stderr.writeln('FAIL runtime shell: $error');
    exit(1);
  }
}
