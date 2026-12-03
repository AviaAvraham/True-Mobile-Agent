// Dart - lib/ui/theme.dart - dark, terminal-adjacent palette
import 'package:flutter/material.dart';

const Color kInk = Color(0xFF0A0B0D);
const Color kPanel = Color(0xFF14161A);
const Color kPanelHi = Color(0xFF1B1E24);
const Color kLine = Color(0xFF272B33);

/// Accent is runtime-mutable: the agent can restyle itself through
/// agent-config.json ("accent": "#RRGGBB") without a rebuild.
Color kAccent = const Color(0xFFFF8A3D);
Color kAccentSoft = const Color(0x22FF8A3D);

void setAccent(Color color) {
  kAccent = color;
  kAccentSoft = color.withValues(alpha: 0.13);
}

const Color kText = Color(0xFFE9EBF0);
const Color kDim = Color(0xFF8B93A1);
const Color kDanger = Color(0xFFFF5F5F);
const Color kDangerSoft = Color(0x22FF5F5F);
const Color kOk = Color(0xFF57D68D);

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
    onPrimary: Color(0xFF1B0F05),
    secondary: kAccent,
    onSecondary: Color(0xFF1B0F05),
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
  );

  return base.copyWith(
    scaffoldBackgroundColor: kInk,
    canvasColor: kInk,
    dividerColor: kLine,
    appBarTheme: const AppBarTheme(
      backgroundColor: kInk,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0,
      centerTitle: false,
      titleTextStyle:
          TextStyle(color: kText, fontSize: 17, fontWeight: FontWeight.w600),
      iconTheme: IconThemeData(color: kDim),
    ),
    textTheme: base.textTheme.apply(bodyColor: kText, displayColor: kText),
    iconTheme: const IconThemeData(color: kDim, size: 20),
    snackBarTheme: const SnackBarThemeData(
      backgroundColor: kPanelHi,
      contentTextStyle: TextStyle(color: kText),
      behavior: SnackBarBehavior.floating,
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: kPanel,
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
    ),
    textSelectionTheme: TextSelectionThemeData(
      cursorColor: kAccent,
      selectionColor: Color(0x33FF8A3D),
      selectionHandleColor: kAccent,
    ),
    switchTheme: SwitchThemeData(
      thumbColor: WidgetStateProperty.resolveWith(
        (states) => states.contains(WidgetState.selected) ? kAccent : kDim,
      ),
      trackColor: WidgetStateProperty.resolveWith(
        (states) =>
            states.contains(WidgetState.selected) ? kAccentSoft : kPanelHi,
      ),
    ),
    bottomSheetTheme: const BottomSheetThemeData(
      backgroundColor: kPanel,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(top: Radius.circular(20))),
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: kPanel,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(18),
          side: const BorderSide(color: kLine)),
    ),
    listTileTheme: const ListTileThemeData(iconColor: kDim, textColor: kText),
  );
}
