import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/session.dart';

void main() {
  test('closing the newest game retains the other task for the same app', () {
    final sessions = Sessions();
    HostSession task(int id, int seq, SessionState state) => HostSession(
      entryId: 'app',
      sessionId: 'game-$id',
      generation: id,
      seq: seq,
      state: state,
    );
    sessions.merge(task(2, 1, SessionState.ready));
    sessions.merge(task(1, 1, SessionState.background));
    expect(sessions.running('app'), hasLength(2));
    sessions.merge(task(2, 2, SessionState.closed));
    expect(sessions.merge(task(2, 1, SessionState.ready)), isFalse);
    expect(sessions.running('app').single.sessionId, 'game-1');
  });
  final fixture = File('../../shared/fixtures/host/sessions.json');
  final cases = jsonDecode(fixture.readAsStringSync())['cases'] as List;
  for (final item in cases) {
    test('Shared native session vector: ${item['name']}', () {
      final sessions = Sessions();
      final entries = <String>{};
      for (final data in [...item['events'], ...item['snapshot']]) {
        final session = HostSession.decode(data);
        entries.add(session.entryId);
        sessions.merge(session);
      }
      expect(
        entries,
        unorderedEquals([
          for (final event in item['expected']) event['entryId'],
        ]),
      );
      for (final event in item['expected']) {
        final current = sessions[event['entryId']]!;
        expect({
          'entryId': current.entryId,
          'sessionId': current.sessionId,
          'generation': current.generation,
          'seq': current.seq,
          'state': current.state.name,
          if (current.errorCode != null) 'errorCode': current.errorCode,
        }, event);
      }
    });
  }
}
