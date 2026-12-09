// Dart - lib/ui/theme.dart - Spectrum Sections palette (dark)
//
// Surface ladder: ink (background) < panel (cards) < panelHi (raised
// rows/chips), fields on their own raised sheet. Sections carry their own
// hues (see settings category tiles); mode chips use warn/accent/danger.
import 'package:flutter/material.dart';

const Color kInk = Color(0xFF15171B);
const Color kPanel = Color(0xFF1E2127);
const Color kPanelHi = Color(0xFF2A2F38);
const Color kField = Color(0xFF242932);
const Color kLine = Color(0xFF404857);

/// Accent is runtime-mutable: the agent can restyle itself through
/// agent-config.json ("accent": "#RRGGBB") without a rebuild.
Color kAccent = const Color(0xFF2DD4BF);
Color kAccentSoft = const Color(0xFF0F3D3A);

void setAccent(Color color) {
  kAccent = color;
  kAccentSoft = color.withValues(alpha: 0.18);
}

const Color kText = Color(0xFFEDEFF3);
const Color kDim = Color(0xFFAFB7C3);
const Color kFaint = Color(0xFF8B94A3);
const Color kDanger = Color(0xFFF87171);
const Color kDangerSoft = Color(0x22F87171);
const Color kOk = Color(0xFF4ADE80);
const Color kWarn = Color(0xFFFBBF24);
const Color kInfo = Color(0xFF7DD3FC);

const TextStyle kMono = TextStyle(
  fontFamily: 'monospace',
  fontFamilyFallback: ['Menlo', 'Courier New'],
  fontSize: 12.5,
  height: 1.4,
  color: kDim,
);

ThemeData buildAppTheme() {
  final scheme = ColorScheme.dark(
    primary: kAccent,
    onPrimary: Color(0xFF022C2A),
    secondary: kAccent,
    onSecondary: Color(0xFF022C2A),
    surface: kPanel,
    onSurface: kText,
    error: kDanger,
    onError: Colors.black,
    outline: kLine,
    surfaceContainerHighest: kPanelHi,
  );

  final base = ThemeData(
    useMaterial3: true,
    brightness: Brightness.dark,
    colorScheme: scheme,
    splashFactory: InkSparkle.splashFactory,
    fontFamily: 'Inter',
    fontFamilyFallback: const ['Roboto', 'sans-serif'],
  );

  return base.copyWith(
    scaffoldBackgroundColor: kInk,
    canvasColor: kInk,
    dividerColor: kLine,
    dividerTheme: const DividerThemeData(
      color: kLine,
      thickness: 1,
      space: 1,
    ),
    appBarTheme: const AppBarTheme(
      backgroundColor: kInk,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0,
      centerTitle: false,
      titleTextStyle:
          TextStyle(color: kText, fontSize: 17, fontWeight: FontWeight.w600),
      iconTheme: IconThemeData(color: kDim),
      shape: Border(bottom: BorderSide(color: kLine)),
    ),
    textTheme: base.textTheme.apply(bodyColor: kText, displayColor: kText),
    iconTheme: const IconThemeData(color: kDim, size: 20),
    snackBarTheme: SnackBarThemeData(
      backgroundColor: kPanelHi,
      contentTextStyle: const TextStyle(color: kText),
      behavior: SnackBarBehavior.floating,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: kLine),
      ),
    ),
    chipTheme: ChipThemeData(
      backgroundColor: kPanelHi,
      selectedColor: kAccentSoft,
      disabledColor: kPanelHi,
      side: const BorderSide(color: kLine),
      labelStyle: const TextStyle(color: kText, fontSize: 12.5),
      secondaryLabelStyle: const TextStyle(color: kText, fontSize: 12.5),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        textStyle: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        side: const BorderSide(color: kLine),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        textStyle: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
        textStyle: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
      ),
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: kField,
      hintStyle: const TextStyle(color: kDim, fontSize: 14),
      labelStyle: const TextStyle(color: kDim),
      contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: const BorderSide(color: kLine),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: const BorderSide(color: kLine),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: kAccent, width: 1.4),
      ),
      errorBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: const BorderSide(color: kDanger),
      ),
      focusedErrorBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: const BorderSide(color: kDanger, width: 1.4),
      ),
    ),
    textSelectionTheme: TextSelectionThemeData(
      cursorColor: kAccent,
      selectionColor: kAccent.withValues(alpha: 0.28),
      selectionHandleColor: kAccent,
    ),
    switchTheme: SwitchThemeData(
      thumbColor: WidgetStateProperty.resolveWith(
        (states) => states.contains(WidgetState.selected)
            ? const Color(0xFF022C2A)
            : kDim,
      ),
      trackColor: WidgetStateProperty.resolveWith(
        (states) =>
            states.contains(WidgetState.selected) ? kAccent : kPanelHi,
      ),
      trackOutlineColor: WidgetStateProperty.resolveWith(
        (states) => states.contains(WidgetState.selected)
            ? Colors.transparent
            : kLine,
      ),
    ),
    bottomSheetTheme: const BottomSheetThemeData(
      backgroundColor: kPanel,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(top: Radius.circular(22))),
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: kPanel,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(20),
          side: const BorderSide(color: kLine)),
    ),
    listTileTheme: const ListTileThemeData(iconColor: kDim, textColor: kText),
  );
}
