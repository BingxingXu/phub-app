import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'business.dart';

/// One channel and one owner per Flutter engine. Only invalidate consumers
/// whose selected fields changed, even while a response streams.
final businessProvider = Provider<Business>((ref) {
  final business = Business();
  void changed() => ref.notifyListeners();
  business.addListener(changed);
  ref.onDispose(() {
    business.removeListener(changed);
    business.dispose();
  });
  unawaited(business.refresh());
  return business;
});

typedef NavigationState = ({int tab, Set<int> visited, bool detail});

class HostNavigation extends Notifier<NavigationState> {
  @override
  NavigationState build() {
    ref.watch(businessProvider.select((b) => b.scope));
    return (tab: 0, visited: const {0}, detail: false);
  }

  void select(int tab) {
    if (tab == state.tab) return;
    state = (
      tab: tab,
      visited: Set.unmodifiable({...state.visited, tab}),
      detail: state.detail,
    );
  }

  void showDetail(bool detail) {
    state = (tab: state.tab, visited: state.visited, detail: detail);
  }
}

final navigationProvider = NotifierProvider<HostNavigation, NavigationState>(
  HostNavigation.new,
);

final draftChangesProvider = Provider.autoDispose<void>((ref) {
  final drafts = ref.watch(businessProvider.select((b) => b.drafts));
  drafts.addListener(ref.notifyListeners);
  ref.onDispose(() => drafts.removeListener(ref.notifyListeners));
});

final inboxProvider = FutureProvider.autoDispose
    .family<List<Conversation>, String>((ref, scope) async {
      final (owner, _) = ref.watch(
        businessProvider.select((b) => (b.scope, b.inboxRevision)),
      );
      if (owner != scope || scope.isEmpty) return const [];
      final rows = await ref.read(businessProvider).conversations();
      return [...rows]..sort((a, b) => b.updatedAt.compareTo(a.updatedAt));
    }, retry: (_, _) => null);

/// A resume invalidates mounted tabs once. A tab's first build already loads
/// its data. Repeated background trips while hidden need only one later read.
class TabRefresh {
  final _pending = <int>{};
  final _versions = <int, int>{};

  int version(int tab) => _versions[tab] ?? 0;

  void invalidate(Set<int> visited) => _pending.addAll(visited);

  bool activate(int tab) {
    if (!_pending.remove(tab)) return false;
    _versions[tab] = version(tab) + 1;
    return true;
  }

  void reset() {
    _pending.clear();
    _versions.clear();
  }
}

// Keep chat controls out of the scaffold's rebuild path.
final chatControlsProvider = Provider(
  (ref) => ref.watch(
    businessProvider.select(
      (b) => (
        b.stateRevision,
        b.error,
        b.busy,
        b.selected,
        b.replaying,
        b.loadingHistory,
        b.hasMore,
        b.messages.isEmpty,
        b.attachment,
        b.pickingImage,
        b.transcribing,
        b.voice,
      ),
    ),
  ),
);
