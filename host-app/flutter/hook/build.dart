import 'dart:io';
import 'package:code_assets/code_assets.dart';
import 'package:hooks/hooks.dart';

void main(List<String> args) => build(args, (input, output) async {
  if (!input.config.buildCodeAssets) return;
  final c = input.config.code;
  final os = c.targetOS;
  final arch = switch (c.targetArchitecture) {
    Architecture.arm64 => 'aarch64',
    Architecture.x64 => 'x86_64',
    Architecture.arm => 'armv7',
    _ => throw UnsupportedError('TinyASR: ${c.targetArchitecture}'),
  };
  final target = switch (os) {
    OS.android =>
      arch == 'armv7' ? 'armv7-linux-androideabi' : '$arch-linux-android',
    OS.macOS => '$arch-apple-darwin',
    OS.iOS =>
      '$arch-apple-ios${arch == 'aarch64' && c.iOS.targetSdk == IOSSdk.iPhoneSimulator ? '-sim' : ''}',
    OS.windows => '$arch-pc-windows-msvc',
    OS.linux => '$arch-unknown-linux-gnu',
    _ => throw UnsupportedError('TinyASR: $os'),
  };
  final src = input.packageRoot.resolve('native/tinyasr/src/');
  final lib = input.outputDirectory.resolve(os.dylibFileName('phub_tinyasr'));
  String androidCompiler() {
    final configured = c.cCompiler?.compiler;
    if (configured != null) return configured.toFilePath();
    final env = Platform.environment;
    final sdk = env['ANDROID_HOME'] ?? env['ANDROID_SDK_ROOT'];
    final ndk = env['ANDROID_NDK_HOME'] ?? '$sdk/ndk/27.0.12077973';
    final host = Platform.isMacOS ? 'darwin' : Platform.operatingSystem;
    final exe = Platform.isWindows ? 'clang.exe' : 'clang';
    return '$ndk/toolchains/llvm/prebuilt/$host-x86_64/bin/$exe';
  }

  final result = await Process.run('rustc', [
    '--target',
    target,
    '--crate-type',
    'cdylib',
    '--crate-name',
    'tinyasr',
    '--edition=2024',
    '--cfg',
    'feature="std"',
    '--cfg',
    'feature="c-api"',
    '--remap-path-prefix=${input.packageRoot.toFilePath()}=phub/',
    '-Copt-level=3',
    '-Cpanic=abort',
    if (os == OS.android) ...[
      '-Clinker=${androidCompiler()}',
      '-Clink-arg=--target=${target.replaceFirst("armv7-", "armv7a-")}${c.android.targetNdkApi}',
      '-Clink-arg=-Wl,-z,max-page-size=16384',
    ],
    '-o',
    lib.toFilePath(),
    src.resolve('lib.rs').toFilePath(),
  ]);
  if (result.exitCode != 0) {
    throw StateError('TinyASR needs Rust for $target. ${result.stderr}');
  }
  output.dependencies.addAll(
    Directory.fromUri(
      src,
    ).listSync(recursive: true).whereType<File>().map((f) => f.uri),
  );
  output.assets.code.add(
    CodeAsset(
      package: input.packageName,
      name: 'host/services/tiny_asr.dart',
      file: lib,
      linkMode: DynamicLoadingBundled(),
    ),
  );
});
