part of '../phub_media.dart';

enum TrackKind { curve, event, segment, summary }

class TrackSpec {
  TrackSpec._(Map row)
    : id = _required(row['id'] as String),
      name = row['name'] as String? ?? row['id'] as String,
      kind = TrackKind.values.byName(row['kind']);
  final String id, name;
  final TrackKind kind;
}

class MediaTrack extends TrackSpec {
  MediaTrack._(this.downloadId, this.durationMs, Map row)
    : producer = _required(row['source']['extension'] as String),
      version = row['source']['version'].toString(),
      digest = row['source']['digest'] as String,
      count = row['count'] as int,
      super._(row);
  final String downloadId, producer, version, digest;
  final int durationMs, count;
}

class TrackList {
  TrackList._(String downloadId, Map result)
    : durationMs = result['durationMs'] as int,
      tracks = List.unmodifiable(
        _rows(result['tracks'])
            .map((r) => MediaTrack._(downloadId, result['durationMs'], r)),
      );
  final int durationMs;
  final List<MediaTrack> tracks;
}

/// A bounded, chronological slice of one track within the requested window.
/// Offsets count entries rather than timestamps, since endpoints may coincide.
class TrackPreviewPage {
  TrackPreviewPage._(this.entries, this.nextOffset);
  final List<TimelineEntry> entries;
  final int? nextOffset;
}

class TimelineEntry {
  TimelineEntry._(Map row, MediaTrack track, int from, int to)
    : startMs = row['startMs'] as int,
      endMs = row['endMs'] as int?,
      availableAtMs = row['availableAtMs'] as int,
      value = row['value'] as num?,
      text = (row['text'] ?? row['label']) as String? {
    final frame =
        track.producer == preparationId && track.id == 'scene.description';
    if (row['track'] != track.id ||
        row['kind'] != track.kind.name ||
        row['source']?['extension'] != track.producer ||
        row['source']?['digest'] != track.digest ||
        startMs < 0 ||
        availableAtMs < startMs ||
        availableAtMs < from ||
        availableAtMs >= to ||
        (endMs != null && (endMs! < startMs || endMs! > track.durationMs)) ||
        ((track.kind == TrackKind.summary || track.kind == TrackKind.segment) &&
            (endMs == null || (!frame && endMs! > availableAtMs))) ||
        (track.kind == TrackKind.curve &&
            (value == null || !value!.isFinite || value! < 0 || value! > 1)) ||
        (text?.length ?? 0) > 4096) {
      throw const FormatException('Invalid timeline preview');
    }
  }
  final int startMs, availableAtMs;
  final int? endMs;
  final num? value;
  final String? text;
}
