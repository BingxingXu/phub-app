import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/avatar_package.dart';

void main() {
  const root = 'android/app/src/main/assets/companion';
  late Uint8List zip;
  late ByteData data;
  late int directory;
  setUp(() {
    zip = File('$root/avatar.zip').readAsBytesSync();
    data = ByteData.sublistView(zip);
    directory = data.getUint32(zip.length - 6, Endian.little);
  });
  test('Android companion digest, physics and expression are preserved', () {
    final card = jsonDecode(File('$root/card.json').readAsStringSync());
    expect(card['avatarSha256'], companionDigest);
    final bundle = AvatarPackage.decode(zip, expected: companionDigest);
    expect(ascii.decode(bundle.moc.sublist(0, 4)), 'MOC3');
    expect(bundle.physics, isNotNull);
    expect(bundle.expressions, hasLength(1));
    expect(bundle.textures, hasLength(1));
  });
  test('Reject a different catalog digest before extraction', () {
    expect(
      () => AvatarPackage.decode(zip, expected: '0' * 64),
      throwsFormatException,
    );
  });
  test('Reject an unsafe name even if the entry is never read', () {
    zip.setRange(directory + 46, directory + 49, ascii.encode('../'));
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
  test('Reject an out-of-range local header before reading it', () {
    data.setUint32(directory + 42, 0xffffffff, Endian.little);
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
  test('Reject a missing model manifest', () {
    final end = directory + 46 + data.getUint16(directory + 28, Endian.little);
    zip[end - 1] = 120;
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
  test('Reject CRC mismatch', () {
    zip[directory + 16] ^= 1;
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
  test('Stop inflation above the declared size', () {
    data.setUint32(directory + 24, 8, Endian.little);
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
  test('Reject encrypted entries and unsupported compression', () {
    data.setUint16(directory + 8, 1, Endian.little);
    data.setUint16(6, 1, Endian.little);
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
    data.setUint16(directory + 8, 0, Endian.little);
    data.setUint16(6, 0, Endian.little);
    data.setUint16(directory + 10, 93, Endian.little);
    data.setUint16(8, 93, Endian.little);
    expect(() => AvatarPackage.decode(zip), throwsFormatException);
  });
}
