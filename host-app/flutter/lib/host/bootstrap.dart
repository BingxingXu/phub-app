import 'package:flutter/foundation.dart'
    show defaultTargetPlatform, LicenseRegistry, LicenseEntryWithLineBreaks;
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter/cupertino.dart' show CupertinoIcons;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';
import '../runner.dart';
import 'shell.dart';
import 'strings.dart';
import 'services/host_state.dart';

Future<void> initializeHost() async {
  WidgetsFlutterBinding.ensureInitialized();
  LicenseRegistry.addLicense(() async* {
    yield LicenseEntryWithLineBreaks([
      'PHub',
      'TinyASR',
    ], await rootBundle.loadString('native/tinyasr/LICENSE'));
  });
  if (defaultTargetPlatform == TargetPlatform.android) {
    await SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
  }
  await LiquidGlassWidgets.initialize();
}

SystemUiOverlayStyle hostOverlay(Brightness brightness) =>
    (brightness == Brightness.dark
            ? SystemUiOverlayStyle.light
            : SystemUiOverlayStyle.dark)
        .copyWith(
          statusBarColor: Colors.transparent,
          systemStatusBarContrastEnforced: false,
          systemNavigationBarColor: Colors.transparent,
          systemNavigationBarDividerColor: Colors.transparent,
          systemNavigationBarIconBrightness: brightness == Brightness.dark
              ? Brightness.light
              : Brightness.dark,
          systemNavigationBarContrastEnforced: false,
        );

// Both the home engine and the transparent runtime engine resolve the same palette.
class HostThemes extends StatefulWidget {
  const HostThemes({super.key, required this.builder});
  final Widget Function(ThemeData light, ThemeData dark, ThemeMode mode)
  builder;
  @override
  State<HostThemes> createState() => _HostThemesState();
}

class _HostThemesState extends State<HostThemes> with WidgetsBindingObserver {
  static const channel = MethodChannel('phub/theme');
  Map? palette;
  int generation = 0;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    channel.setMethodCallHandler((call) async {
      if (call.method == 'changed') await refresh();
    });
    refresh();
  }

  Future<void> refresh() async {
    final request = ++generation;
    try {
      final next = await channel.invokeMapMethod<String, dynamic>('read');
      if (mounted &&
          request == generation &&
          (palette?['light'] != next?['light'] ||
              palette?['dark'] != next?['dark'] ||
              palette?['appearance'] != next?['appearance'])) {
        setState(() => palette = next);
      }
    } on MissingPluginException {
      // Test and standalone engines can use the default host palette.
    } on PlatformException {
      // Retain the last available system colors.
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) refresh();
  }

  @override
  void didChangePlatformBrightness() => refresh();
  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    channel.setMethodCallHandler(null);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.builder(
    hostTheme(Brightness.light, systemColor: palette?['light']),
    hostTheme(Brightness.dark, systemColor: palette?['dark']),
    switch (palette?['appearance']) {
      'dark' => ThemeMode.dark,
      'light' => ThemeMode.light,
      _ => ThemeMode.system,
    },
  );
}

ThemeData hostTheme(Brightness brightness, {int? systemColor}) {
  final dark = brightness == Brightness.dark;
  final seed = Color(systemColor ?? (dark ? 0xffd9a7ff : 0xff7929a8));
  final background = Color(dark ? 0xff101114 : 0xfff2f2f6);
  final surface = Color(dark ? 0xff1b1d22 : 0xffffffff);
  final ink = Color(dark ? 0xfff5f5f7 : 0xff15151a);
  final generated = ColorScheme.fromSeed(
    seedColor: seed,
    brightness: brightness,
  );
  // Pale system tints need a darker tone on white, and vice versa.
  final accent =
      (dark ? seed.computeLuminance() < .26 : seed.computeLuminance() > .183)
      ? generated.primary
      : seed;
  final scheme = generated.copyWith(
    primary: accent,
    secondary: accent,
    onPrimary: dark ? background : Colors.white,
    onSecondary: dark ? background : Colors.white,
    primaryContainer: Color.alphaBlend(accent.withValues(alpha: .14), surface),
    onPrimaryContainer: ink,
    surface: surface,
    surfaceContainerLowest: surface,
    surfaceContainerLow: Color(dark ? 0xff292b32 : 0xfff5f6f8),
    onSurface: ink,
    onSurfaceVariant: Color(dark ? 0xffbdbec6 : 0xff62636d),
    outline: Color(dark ? 0xff35373e : 0xffe1e2e7),
    error: Color(dark ? 0xffffa7ad : 0xffac243e),
  );
  final theme = ThemeData(
    colorScheme: scheme,
    useMaterial3: true,
    actionIconTheme: ActionIconThemeData(
      backButtonIconBuilder: (_) => const Icon(CupertinoIcons.chevron_back),
      closeButtonIconBuilder: (_) => const Icon(CupertinoIcons.xmark),
    ),
    scaffoldBackgroundColor: background,
    fontFamilyFallback: const ['Noto Sans CJK SC', 'PingFang SC'],
    appBarTheme: AppBarTheme(
      systemOverlayStyle: hostOverlay(brightness),
      backgroundColor: background,
      foregroundColor: ink,
      centerTitle: false,
    ),
    listTileTheme: ListTileThemeData(
      iconColor: accent,
      textColor: ink,
      contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 3),
      minLeadingWidth: 32,
      horizontalTitleGap: 12,
      titleTextStyle: TextStyle(
        color: ink,
        fontSize: 16,
        fontWeight: FontWeight.w500,
      ),
      subtitleTextStyle: TextStyle(
        color: scheme.onSurfaceVariant,
        fontSize: 13,
        height: 1.4,
      ),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(minimumSize: const Size(64, 46)),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(minimumSize: const Size(64, 46)),
    ),
    dividerTheme: DividerThemeData(color: scheme.outline, thickness: .5),
  );
  final colors = theme.colorScheme;
  const corners = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(24)),
  );
  return theme.copyWith(
    cardTheme: CardThemeData(
      elevation: 0,
      shape: corners,
      color: colors.surfaceContainerLowest.withValues(alpha: .86),
    ),
    dialogTheme: DialogThemeData(
      shape: corners,
      backgroundColor: colors.surface,
    ),
    bottomSheetTheme: BottomSheetThemeData(
      elevation: 0,
      showDragHandle: true,
      backgroundColor: colors.surface.withValues(alpha: .98),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(30)),
      ),
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: colors.surfaceContainerLow,
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(16),
        borderSide: BorderSide.none,
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(16),
        borderSide: BorderSide(color: colors.primary),
      ),
    ),
  );
}

class HostApp extends StatelessWidget {
  const HostApp({super.key, this.sessions, this.nativeMac = false});
  final List<Session>? sessions;
  final bool nativeMac;
  @override
  Widget build(BuildContext context) => ProviderScope(
    child: HostThemes(
      builder: (light, dark, _) => Consumer(
        builder: (context, ref, _) {
          final (appearance, language) = ref.watch(
            businessProvider.select((b) => (b.appearance, b.language)),
          );
          return MaterialApp(
            themeMode: switch (appearance) {
              'light' => ThemeMode.light,
              'dark' => ThemeMode.dark,
              _ => ThemeMode.system,
            },
            darkTheme: dark,
            locale: language.isEmpty ? null : Locale(language),

            builder: (context, child) => AnnotatedRegion<SystemUiOverlayStyle>(
              value: hostOverlay(Theme.of(context).brightness),
              child: child!,
            ),
            title: 'PHub',
            supportedLocales: const [Locale('zh'), Locale('en')],
            localizationsDelegates: const [
              HostStrings.delegate,
              ...GlobalMaterialLocalizations.delegates,
            ],
            debugShowCheckedModeBanner: false,
            restorationScopeId: 'phub',
            theme: light,
            home: HostShell(sessions: sessions, nativeMac: nativeMac),
          );
        },
      ),
    ),
  );
}
