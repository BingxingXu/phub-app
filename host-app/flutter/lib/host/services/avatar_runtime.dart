import 'dart:ffi';
import 'dart:io';

final avatarAvailable = _available();
bool _available() {
  try {
    final library = Platform.isWindows
        ? DynamicLibrary.executable()
        : DynamicLibrary.process();
    return library.lookupFunction<Int32 Function(), int Function()>(
          'phub_avatar_version',
        )() ==
        1;
  } catch (_) {
    return false;
  }
}
