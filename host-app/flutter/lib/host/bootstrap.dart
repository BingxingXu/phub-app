import 'package:flutter/foundation.dart'
    show defaultTargetPlatform, LicenseRegistry, LicenseEntryWithLineBreaks;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:cupertino_ui/cupertino_ui.dart'
    show CupertinoColors, CupertinoDynamicColor, CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:window_manager/window_manager.dart' as wm;
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

import '../runner.dart';
import 'pages/image_studio.dart';
import 'palette.dart';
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
  String? appearance;
  HostPalette selected = HostPalette.neutral;
  int generation = 0;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    channel.setMethodCallHandler((call) async {
      if (call.method == 'changed') await refresh();
    });
    refresh();
    restorePalette();
  }

  Future<void> restorePalette() async {
    final previous = selected;
    try {
      final stored = await HostPalette.read();
      if (mounted && selected == previous && stored != selected) {
        setState(() => selected = stored);
      }
    } on Exception {
      // Standalone engines and tests may have no application support directory.
    }
  }

  Future<void> select(HostPalette next) async {
    if (next == selected) return;
    await next.save();
    if (mounted) setState(() => selected = next);
  }

  Future<void> refresh() async {
    final request = ++generation;
    try {
      final next = await channel.invokeMapMethod<String, dynamic>('read');
      final mode = next?['appearance'] as String?;
      if (mounted && request == generation && appearance != mode) {
        setState(() => appearance = mode);
      }
    } on MissingPluginException {
      // Test and standalone engines can use the default host palette.
    } on PlatformException {
      // Retain the last available appearance.
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      refresh();
      restorePalette();
    }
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
  Widget build(BuildContext context) => PaletteScope(
    current: selected,
    select: select,
    child: widget.builder(
      hostTheme(Brightness.light, systemColor: selected.light),
      hostTheme(Brightness.dark, systemColor: selected.dark),
      switch (appearance) {
        'dark' => ThemeMode.dark,
        'light' => ThemeMode.light,
        _ => ThemeMode.system,
      },
    ),
  );
}

// Resolve against the requested theme, even when the user overrides device brightness.
Color _ios(CupertinoDynamicColor color, Brightness brightness) =>
    brightness == Brightness.dark ? color.darkColor : color.color;

(Color, ColorScheme) _neutralPalette(Brightness brightness) {
  Color resolve(CupertinoDynamicColor color) => _ios(color, brightness);
  final blue = resolve(CupertinoColors.systemBlue);
  final red = resolve(CupertinoColors.systemRed);
  final ink = resolve(CupertinoColors.label);
  final panel = resolve(CupertinoColors.secondarySystemGroupedBackground);
  final inset = resolve(CupertinoColors.tertiarySystemGroupedBackground);
  final scheme = ColorScheme(
    brightness: brightness,
    primary: blue,
    onPrimary: Colors.white,
    primaryContainer: Color.alphaBlend(blue.withValues(alpha: .14), panel),
    onPrimaryContainer: ink,
    secondary: blue,
    onSecondary: Colors.white,
    secondaryContainer: inset,
    onSecondaryContainer: ink,
    surface: panel,
    surfaceTint: Colors.transparent,
    surfaceContainerLow: inset,
    surfaceContainerHighest: inset,
    onSurface: ink,
    onSurfaceVariant: resolve(CupertinoColors.secondaryLabel),
    outline: resolve(CupertinoColors.opaqueSeparator),
    outlineVariant: resolve(CupertinoColors.separator),
    error: red,
    onError: Colors.white,
    errorContainer: Color.alphaBlend(red.withValues(alpha: .14), panel),
    onErrorContainer: ink,
  );
  return (resolve(CupertinoColors.systemGroupedBackground), scheme);
}

(Color, ColorScheme) _tintedPalette(Brightness brightness, Color seed) {
  final dark = brightness == Brightness.dark;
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
  // A soft wash behind the glass keeps the accent visible through clear panels.
  Color tint(int base, double amount) =>
      Color.alphaBlend(accent.withValues(alpha: amount), Color(base));
  final background = dark ? tint(0xff0b0d11, .055) : tint(0xfff8f9fc, .065);
  final surface = dark ? tint(0xff16181d, .055) : tint(0xffffffff, .016);
  final scheme = generated.copyWith(
    primary: accent,
    secondary: accent,
    onPrimary: dark ? background : Colors.white,
    onSecondary: dark ? background : Colors.white,
    primaryContainer: Color.alphaBlend(accent.withValues(alpha: .14), surface),
    onPrimaryContainer: ink,
    surface: surface,
    surfaceContainerLowest: surface,
    surfaceContainerLow: dark ? tint(0xff24262b, .06) : tint(0xfffafbfc, .045),
    onSurface: ink,
    onSurfaceVariant: Color(dark ? 0xffbdbec6 : 0xff62636d),
    outline: Color(dark ? 0xff35373e : 0xffe1e2e7),
    error: Color(dark ? 0xffffa7ad : 0xffac243e),
  );
  return (background, scheme);
}

ThemeData hostTheme(Brightness brightness, {int? systemColor}) {
  final (background, scheme) = systemColor == null
      ? _neutralPalette(brightness)
      : _tintedPalette(brightness, Color(systemColor));
  final ink = scheme.onSurface;
  final theme = ThemeData(
    switchTheme: systemColor == null
        ? SwitchThemeData(
            trackColor: WidgetStateProperty.resolveWith(
              (states) =>
                  states.contains(WidgetState.selected) &&
                      !states.contains(WidgetState.disabled)
                  ? _ios(CupertinoColors.systemGreen, brightness)
                  : null,
            ),
          )
        : null,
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
      iconColor: scheme.primary,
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
    dividerTheme: DividerThemeData(
      color: systemColor == null ? scheme.outlineVariant : scheme.outline,
      thickness: .5,
    ),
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
  const HostApp({
    super.key,
    this.sessions,
    this.nativeMac = false,
    this.window,
  });
  final wm.Window? window;
  final List<Session>? sessions;
  final bool nativeMac;

  Widget _frame(BuildContext context, Widget child) {
    final host = window;
    if (host == null) return child;
    final theme = Theme.of(context);
    return Column(
      children: [
        ColoredBox(
          color: theme.scaffoldBackgroundColor,
          child: SizedBox(
            height: wm.kWindowCaptionHeight,
            width: double.infinity,
            child: nativeMac
                ? wm.DragToMoveArea(
                    window: host,
                    child: const SizedBox.expand(),
                  )
                : wm.WindowCaption(
                    window: host,
                    brightness: theme.brightness,
                    backgroundColor: Colors.transparent,
                  ),
          ),
        ),
        Expanded(child: child),
      ],
    );
  }

  @override
  Widget build(BuildContext context) => ProviderScope(
    child: HostThemes(
      builder: (light, dark, _) => Consumer(
        builder: (context, ref, _) {
          final (appearance, language) = ref.watch(
            businessProvider.select((b) => (b.appearance, b.language)),
          );
          return MaterialApp(
            navigatorKey: studioNavigator,
            themeMode: switch (appearance) {
              'light' => ThemeMode.light,
              'dark' => ThemeMode.dark,
              _ => ThemeMode.system,
            },
            darkTheme: dark,
            locale: language.isEmpty ? null : Locale(language),

            builder: (context, child) => AnnotatedRegion<SystemUiOverlayStyle>(
              value: hostOverlay(Theme.of(context).brightness),
              child: _frame(context, child!),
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
