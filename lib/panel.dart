import 'package:flutter/material.dart';

// Coredoit Panel's Kit.kt: Coredoit palette, Plate, Title and Choice.
const canvas = Color(0xff0d0f12);
const surface = Color(0xff191c22);
const ink = Color(0xfff7f7f4);
const accent = Color(0xffffd400);
const muted = Color(0xffacb3c2);
const mint = Color(0xff61e6bf);
const rose = Color(0xffff899e);
const line = Color(0x18f7f7f4);
const secondary = Color(0x0ff7f7f4);

TextStyle label(
  double size, {
  Color color = ink,
  FontWeight weight = FontWeight.w400,
  bool mono = false,
}) => TextStyle(
  fontSize: size,
  color: color,
  height: 1.32,
  fontWeight: weight,
  letterSpacing: 0,
  fontFamily: mono ? 'monospace' : 'Roboto',
);

ThemeData panelTheme() {
  const colors = ColorScheme.dark(
    primary: accent,
    onPrimary: canvas,
    secondary: accent,
    onSecondary: canvas,
    surface: surface,
    onSurface: ink,
    onSurfaceVariant: muted,
    outlineVariant: line,
    error: rose,
  );
  return ThemeData(
    colorScheme: colors,
    scaffoldBackgroundColor: canvas,
    dividerTheme: const DividerThemeData(thickness: 1, space: 1, color: line),
    iconButtonTheme: IconButtonThemeData(
      style: IconButton.styleFrom(foregroundColor: ink, iconSize: 22),
    ),
    textTheme: TextTheme(
      bodyMedium: label(14),
      bodyLarge: label(15),
      bodySmall: label(13, color: muted),
      titleMedium: label(15, weight: FontWeight.w600),
    ),
    switchTheme: SwitchThemeData(
      trackColor: WidgetStateProperty.resolveWith(
        (s) => s.contains(WidgetState.disabled)
            ? secondary
            : s.contains(WidgetState.selected)
            ? accent
            : const Color(0xff343239),
      ),
    ),
  );
}

class CoredoitLogo extends StatelessWidget {
  const CoredoitLogo({super.key, required this.size});
  final double size;
  @override
  Widget build(BuildContext context) =>
      CustomPaint(size: Size.square(size), painter: const _LogoPainter());
}

class _LogoPainter extends CustomPainter {
  const _LogoPainter();
  @override
  void paint(Canvas canvas, Size size) {
    // Original 64 x 64 vector from Coredoit Panel branding/logo.svg.
    canvas.scale(size.width / 64);
    canvas.drawRRect(
      RRect.fromRectAndRadius(
        const Rect.fromLTWH(0, 0, 64, 64),
        const Radius.circular(14),
      ),
      Paint()..color = accent,
    );
    final mark = Path()
      ..moveTo(32, 18)
      ..lineTo(46, 18)
      ..lineTo(46, 28)
      ..lineTo(32, 28)
      ..arcToPoint(
        const Offset(32, 36),
        radius: const Radius.circular(4),
        clockwise: false,
      )
      ..lineTo(46, 36)
      ..lineTo(46, 46)
      ..lineTo(32, 46)
      ..arcToPoint(const Offset(32, 18), radius: const Radius.circular(14))
      ..close();
    canvas.drawPath(mark, Paint()..color = const Color(0xeb000000));
  }

  @override
  bool shouldRepaint(_LogoPainter oldDelegate) => false;
}

class Panel extends StatelessWidget {
  const Panel(
    this.title,
    this.icon, {
    super.key,
    required this.children,
    this.trailing,
  });
  final String title;
  final IconData icon;
  final List<Widget> children;
  final Widget? trailing;
  @override
  Widget build(BuildContext context) {
    final compact = MediaQuery.sizeOf(context).width < 720;
    return Material(
      color: surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(22),
        side: const BorderSide(color: line),
      ),
      child: Padding(
        padding: EdgeInsets.all(compact ? 14 : 20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 26),
              child: Row(
                children: [
                  Icon(icon, color: accent, size: 22),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Semantics(
                      header: true,
                      child: Text(
                        title,
                        style: label(
                          compact ? 15 : 17,
                          weight: FontWeight.w600,
                        ),
                      ),
                    ),
                  ),
                  ?trailing,
                ],
              ),
            ),
            const SizedBox(height: 14),
            const Divider(),
            const SizedBox(height: 9),
            ...children,
          ],
        ),
      ),
    );
  }
}

class Choice extends StatelessWidget {
  const Choice(
    this.text,
    this.icon, {
    super.key,
    required this.onPressed,
    this.highlight = false,
  });
  final String text;
  final IconData icon;
  final VoidCallback? onPressed;
  final bool highlight;
  @override
  Widget build(BuildContext context) {
    final selected = highlight && onPressed != null;
    final color = selected ? accent : ink;
    return FilledButton(
      onPressed: onPressed,
      style: FilledButton.styleFrom(
        textStyle: label(14, weight: FontWeight.w500),
        foregroundColor: color,
        iconColor: color,
        disabledForegroundColor: muted.withValues(alpha: .55),
        disabledIconColor: muted.withValues(alpha: .55),
        backgroundColor: selected ? accent.withValues(alpha: .15) : secondary,
        disabledBackgroundColor: secondary,
        minimumSize: const Size(0, 44),
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          Icon(icon, size: 19),
          const SizedBox(width: 7),
          Flexible(child: Text(text, textAlign: TextAlign.center)),
        ],
      ),
    );
  }
}

/// The one next step of a screen: solid colour, full width.
class ActionButton extends StatelessWidget {
  const ActionButton(
    this.text,
    this.icon, {
    super.key,
    required this.onPressed,
    this.color = accent,
    this.quiet = false,
  });
  final String text;
  final IconData icon;
  final VoidCallback? onPressed;
  final Color color;

  /// Beside the main step: the same size, without its solid colour.
  final bool quiet;

  @override
  Widget build(BuildContext context) => FilledButton.icon(
    style: FilledButton.styleFrom(
      minimumSize: Size(
        double.infinity,
        MediaQuery.sizeOf(context).height < 480 ? 46 : 52,
      ),
      backgroundColor: quiet ? surface : color,
      foregroundColor: quiet ? color : canvas,
      side: quiet ? const BorderSide(color: line) : null,
      textStyle: label(15, weight: FontWeight.w600),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
    ),
    label: Text(text, textAlign: TextAlign.center),
    icon: Icon(icon),
    onPressed: onPressed,
  );
}

/// Keeps the next step on screen while everything else scrolls.
class ActionBar extends StatelessWidget {
  const ActionBar(this.children, {super.key, this.side = 16});
  final List<Widget> children;
  final double side;

  @override
  Widget build(BuildContext context) => SafeArea(
    top: false,
    minimum: EdgeInsets.fromLTRB(side, 8, side, 12),
    child: Align(
      heightFactor: 1,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 600),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 6,
          children: children,
        ),
      ),
    ),
  );
}
