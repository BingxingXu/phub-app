import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/model_tasks.dart';

void main() {
  test(
    'background work is exclusive until a fresh read confirms completion',
    () async {
      final jobs = ModelTasks();
      Future<Map> run(String op, bool working) =>
          jobs.run(op, () async => {'working': working});
      final delayed = Completer<Map>();
      final old = jobs.run('read', () => delayed.future);
      await run('download', true);
      delayed.complete({'working': false});
      await expectLater(old, throwsA(isA<PlatformException>()));
      for (final op in [
        'import',
        'select',
        'delete',
        'benchmark',
        'refresh',
        'cloud',
      ]) {
        await expectLater(run(op, false), throwsA(isA<PlatformException>()));
      }
      await run('cancel', true);
      await expectLater(
        run('select', false),
        throwsA(isA<PlatformException>()),
      );
      await run('read', false);
      await run('benchmark', true);
      await run('read', false);
      await run('select', false);
    },
  );
  test('cancel and account changes invalidate delayed results', () async {
    final jobs = ModelTasks();
    for (final action in ['import', 'benchmark']) {
      final delayed = Completer<Map>();
      final old = jobs.run(action, () => delayed.future);
      if (action == 'import') {
        await jobs.run('cancel', () async => {'working': false});
      } else {
        jobs.clear();
      }
      delayed.complete({'working': true});
      await expectLater(old, throwsA(isA<PlatformException>()));
      await jobs.run('delete', () async => {});
    }
  });
}
