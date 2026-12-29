import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';

import 'runner.dart';

class AppIcon extends StatelessWidget {
  const AppIcon(this.app, {super.key});
  final MiniApp app;

  @override
  Widget build(BuildContext context) => ExcludeSemantics(
    child: Container(
      height: 64,
      width: 64,
      decoration: const ShapeDecoration(
        shape: RoundedSuperellipseBorder(
          borderRadius: BorderRadius.all(Radius.circular(18)),
        ),
        shadows: [
          BoxShadow(
            color: Color(0x25162452),
            blurRadius: 10,
            offset: Offset(0, 4),
          ),
        ],
      ),
      child: ClipRSuperellipse(
        borderRadius: BorderRadius.circular(18),
        child: switch (app.icon) {
          _ when app.art != null && app.icon != PreviewIcon.star => _image(),
          PreviewIcon.radio => const ColoredBox(
            color: Color(0xff29335d),
            child: Icon(
              CupertinoIcons.waveform,
              color: Color(0xffffc978),
              size: 42,
            ),
          ),
          PreviewIcon.video => const ColoredBox(
            color: Color(0xffe8799c),
            child: Icon(CupertinoIcons.tv_fill, color: Colors.white),
          ),
          PreviewIcon.pets => const ColoredBox(
            color: Color(0xff197e8a),
            child: Icon(CupertinoIcons.paw_solid, color: Colors.white),
          ),
          PreviewIcon.orbit => const ColoredBox(
            color: Color(0xff5174d8),
            child: Icon(
              CupertinoIcons.circle_grid_hex_fill,
              color: Colors.white,
            ),
          ),
          PreviewIcon.maze => const Icon(CupertinoIcons.gamecontroller),
          PreviewIcon.play => const DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                colors: [
                  Color(0xffb3fff2),
                  Color(0xff69ebca),
                  Color(0xff2acaa7),
                ],
              ),
            ),
            child: Icon(
              CupertinoIcons.play_fill,
              size: 48,
              color: Color(0xff092824),
            ),
          ),
          PreviewIcon.star => DecoratedBox(
            decoration: const BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                colors: [Color(0xff4b3bbc), Color(0xff9675ed)],
              ),
            ),
            child: Padding(
              padding: const EdgeInsets.all(4),
              child: app.art == null
                  ? const Icon(CupertinoIcons.gamecontroller)
                  : _image(),
            ),
          ),
        },
      ),
    ),
  );

  Widget _image() => Image.memory(
    app.art!,
    errorBuilder: (_, _, _) => const Icon(CupertinoIcons.gamecontroller),
  );
}

// Vector paths from workbench/web/phub.svg.
class PHubMark extends CustomPainter {
  const PHubMark();

  @override
  void paint(Canvas canvas, Size size) {
    canvas.scale(size.width / 42, size.height / 44);
    const gradient = LinearGradient(
      begin: Alignment.topLeft,
      end: Alignment(0.6, 1),
      colors: [Color(0xff8439eb), Color(0xffdbadff), Color(0xff9556f2)],
      stops: [0, 0.6, 1],
    );
    canvas.drawPath(
      Path()
        ..moveTo(2, 42)
        ..lineTo(10, 12)
        ..quadraticBezierTo(12, 3, 21, 3)
        ..lineTo(30, 3)
        ..cubicTo(46, 4, 42, 29, 28, 29)
        ..lineTo(18, 29)
        ..lineTo(15, 39)
        ..close(),
      Paint()
        ..shader = gradient.createShader(const Rect.fromLTRB(2, 3, 41, 42)),
    );
    canvas.drawPath(
      Path()
        ..moveTo(18, 29)
        ..lineTo(22, 14)
        ..quadraticBezierTo(23, 8, 31, 5)
        ..lineTo(16, 8)
        ..close(),
      Paint()..color = const Color(0x998130d0),
    );
    canvas.drawPath(
      Path()
        ..moveTo(11, 10)
        ..quadraticBezierTo(14, 3, 21, 3)
        ..lineTo(30, 3)
        ..quadraticBezierTo(43, 4, 40, 17)
        ..cubicTo(26, 23, 23, 5, 11, 10),
      Paint()
        ..shader = gradient.createShader(const Rect.fromLTRB(11, 3, 41, 18)),
    );
  }

  @override
  bool shouldRepaint(PHubMark oldDelegate) => false;
}

// Broad, static folds keep the refraction visible around the glass edges.
class Wallpaper extends CustomPainter {
  const Wallpaper();

  @override
  void paint(Canvas canvas, Size size) {
    canvas.scale(size.width / 840, size.height / 572);
    const rect = Rect.fromLTWH(0, 0, 840, 572);
    canvas.drawRect(
      rect,
      Paint()
        ..shader = const LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: [Color(0xffb3dcff), Color(0xffe8ebff), Color(0xffefd8ff)],
        ).createShader(rect),
    );

    void fold(Path path, List<Color> colors, Offset start, Offset end) {
      canvas.drawPath(
        path,
        Paint()
          ..shader = LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: colors,
          ).createShader(Rect.fromPoints(start, end)),
      );
    }

    fold(
      Path()
        ..moveTo(265, 0)
        ..cubicTo(580, 65, 550, 360, 840, 475)
        ..lineTo(840, 0)
        ..close(),
      const [Color(0x90ffffff), Color(0xffbec2fc), Color(0xff997bee)],
      const Offset(0, 0),
      const Offset(840, 500),
    );
    fold(
      Path()
        ..moveTo(840, 32)
        ..cubicTo(685, 301, 308, 217, 242, 572)
        ..lineTo(840, 572)
        ..close(),
      const [Color(0xff9d91ff), Color(0xffebceff), Color(0xffffe2ef)],
      const Offset(0, 60),
      const Offset(840, 540),
    );
    fold(
      Path()
        ..moveTo(0, 75)
        ..cubicTo(67, 364, 459, 312, 668, 572)
        ..lineTo(0, 572)
        ..close(),
      const [Color(0xff78acfa), Color(0xff8ba6ff), Color(0xffc7edff)],
      const Offset(0, 100),
      const Offset(840, 570),
    );
    fold(
      Path()
        ..moveTo(0, 367)
        ..cubicTo(131, 569, 480, 444, 660, 572)
        ..lineTo(0, 572)
        ..close(),
      const [Color(0xffdffaff), Color(0xff83dcff)],
      const Offset(0, 370),
      const Offset(840, 590),
    );
  }

  @override
  bool shouldRepaint(Wallpaper oldDelegate) => false;
}
