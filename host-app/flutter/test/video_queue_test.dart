import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/video_queue.dart';

void main() {
  late List<VideoArguments> calls;
  late Map<String, dynamic> state;
  late Map<String, dynamic> clip;
  const download = {
    'id': 'one',
    'action': 'download',
    'afterDownload': {
      'sound': true,
      'plugins': ['approvedDigest'],
    },
  };

  setUp(() {
    clip = {'id': 'one', 'active': true, 'local': false};
    state = {
      'pageDownloads': true,
      'videos': [clip],
      'hooks': [
        {'id': 'approvedDigest'},
      ],
      'audioModel': {'installed': true},
      'analysisBusy': false,
    };
    calls = [];
  });
  // Create the queue inside each widget test so its Future chain uses the test clock.
  VideoQueue start() {
    final queue = VideoQueue((args) async {
      calls.add(args);
      return state;
    });
    addTearDown(queue.close);
    return queue;
  }

  testWidgets(
    'starts once after publication and after preparation releases the worker',
    (t) async {
      final queue = start();
      await queue.call(download);
      expect(calls.single, {
        'page': 'profile.videos',
        'action': 'download',
        'id': 'one',
      });
      await t.pump(const Duration(seconds: 2));
      expect(calls.last['action'], 'read');
      clip.addAll({'active': false, 'local': true});
      state['analysisBusy'] = true;
      await t.pump(const Duration(seconds: 2));
      expect(calls.last['action'], 'read');
      state['analysisBusy'] = false;
      await t.pump(const Duration(seconds: 2));
      expect(calls.last, {
        'page': 'profile.videos',
        'action': 'redo',
        'id': 'one',
        'sound': true,
        'plugins': ['approvedDigest'],
      });
      await queue.call({'action': 'read'});
      expect(calls.where((a) => a['action'] == 'redo'), hasLength(1));
    },
  );

  for (final change in ['dropPlan', 'discard', 'uninstall', 'close']) {
    testWidgets('does not analyze after $change', (t) async {
      final queue = start();
      await queue.call(download);
      if (change == 'close') {
        queue.close();
      } else {
        if (change == 'uninstall') {
          state['hooks'] = [
            {'id': 'replacement'},
          ];
        }
        await queue.call({
          'action': change,
          'id': change == 'uninstall' ? 'approvedDigest' : 'one',
        });
      }
      clip.addAll({'active': false, 'local': true});
      await t.pump(const Duration(seconds: 3));
      expect(calls.where((a) => a['action'] == 'redo'), isEmpty);
    });
  }

  testWidgets('charging limits analysis without delaying the download', (
    t,
  ) async {
    final queue = start();
    state['onPower'] = false;
    await queue.call({
      ...download,
      'wifi': true,
      'afterDownload': {'sound': true, 'plugins': <String>[], 'charge': true},
    });
    expect(calls.single['wifi'], true);
    clip.addAll({'active': false, 'local': true});
    await t.pump(const Duration(seconds: 2));
    expect(calls.last['action'], 'read');
    state['onPower'] = true;
    await t.pump(const Duration(seconds: 2));
    expect(calls.last['action'], 'redo');
    expect(calls.last.containsKey('charge'), isFalse);
  });

  testWidgets('paused transfers keep the plan without polling', (t) async {
    final queue = start();
    await queue.call(download);
    clip['active'] = false;
    await queue.call({'action': 'pause', 'id': 'one'});
    await t.pump(const Duration(seconds: 3));
    expect(calls.last['action'], 'pause');
    clip['active'] = true;
    await queue.call({'action': 'resume', 'id': 'one'});
    clip.addAll({'active': false, 'local': true});
    await t.pump(const Duration(seconds: 2));
    expect(calls.last['action'], 'redo');
  });
}
