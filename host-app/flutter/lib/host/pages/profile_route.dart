import 'package:material_ui/material_ui.dart';

/// Keep Android's predictive back gesture and the platform transition, but
/// use a shorter animation for the frequent trips into settings.
class _AndroidProfileRoute<T> extends MaterialPageRoute<T> {
  _AndroidProfileRoute({required super.settings, required super.builder});

  @override
  Duration get transitionDuration => const Duration(milliseconds: 280);

  @override
  Duration get reverseTransitionDuration => const Duration(milliseconds: 230);
}

Future<void> pushProfilePage<T>(
  BuildContext context,
  String name,
  WidgetBuilder builder,
) async {
  final settings = RouteSettings(name: name);
  final route = Theme.of(context).platform == TargetPlatform.android
      ? _AndroidProfileRoute<T>(settings: settings, builder: builder)
      : MaterialPageRoute<T>(settings: settings, builder: builder);
  await Navigator.of(context).push<T>(route);
  // push() resolves at the start of pop. Leave any parent reads until the
  // animation and the outgoing route's disposal have both finished.
  await route.completed;
}
