// Dart - lib/core/location.dart - coordinates as a composer snippet

/// The text the attach menu inserts for the device's current position.
///
/// Kept free of Flutter and of the bridge so the exact shape is unit-tested;
/// the numbers come from the native `currentLocation` call, never from a guess.
String formatLocationSnippet(double lat, double lon) {
  final la = lat.toStringAsFixed(5);
  final lo = lon.toStringAsFixed(5);
  return 'Location: $la, $lo\nhttps://maps.google.com/?q=$la,$lo';
}
