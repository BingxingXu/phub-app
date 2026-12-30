import 'dart:async';

import 'package:flutter/services.dart';

import 'channel.dart';

/// Only explicit retryable errors allow displaying previously verified data.
/// In particular a permission or identity failure discards the snapshot.
bool temporaryReadFailure(Object error) {
  if (error is ParallelWaitError<Object?, (AsyncError?, AsyncError?)>) {
    final (first, second) = error.errors;
    return [first, second].nonNulls.every((e) => temporaryReadFailure(e.error));
  }
  return error is TimeoutException ||
      error is PlatformException &&
          const {
            'failed',
            'busy',
            'timeout',
            'unavailable',
            'network',
            'offline',
          }.contains(error.code);
}

/// Scoped to a single panel. The widget key replaces it when the owner or
/// capability changes. A superseded future must not become the next fallback.
class PanelSnapshot<T> {
  T? _last;
  int _revision = 0;

  Future<({T? data, Object? error})> read(Future<T> Function() load) async {
    final request = ++_revision;
    try {
      final data = await load();
      if (request == _revision) _last = data;
      return (data: data, error: null);
    } catch (error) {
      if (request == _revision && !temporaryReadFailure(error)) _last = null;
      return (data: request == _revision ? _last : null, error: error);
    }
  }
}

/// Keep the loaded window on resume. Native hosts bound individual queries,
/// so never send an arbitrarily large limit even after many page loads.
class RecentApps {
  static const pageSize = 15;
  int visible = pageSize;
  List<RecentGame> rows = const [];
  bool more = false;

  void reveal() {
    visible += pageSize;
    more = rows.length > visible;
  }

  void replace(
    List<RecentGame> items, {
    required bool stored,
    required bool reset,
  }) {
    if (reset) visible = pageSize;
    more = items.length > visible;
    rows = stored ? items : items.take(visible).toList();
  }

  void append(List<RecentGame> items) {
    final before = rows.length;
    final seen = rows.map((row) => row.handle).toSet();
    rows = [
      ...rows,
      ...items.take(pageSize).where((row) => seen.add(row.handle)),
    ];
    more = items.length > pageSize && rows.length > before;
    if (rows.length > before) visible += pageSize;
  }

  Future<List<RecentGame>> reload(
    HostChannel host, {
    required bool reset,
    required bool Function() current,
  }) async {
    final limit = reset ? pageSize : visible;
    final result = <RecentGame>[];
    while (current()) {
      final page = await host.recent(
        offset: result.length,
        limit: pageSize + 1,
      );
      if (page.length <= pageSize || result.length + pageSize >= limit) {
        result.addAll(page);
        break;
      }
      result.addAll(page.take(pageSize));
    }
    return result;
  }
}
