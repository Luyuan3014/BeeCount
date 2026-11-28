import 'dart:io';

import 'package:flutter/painting.dart';

/// Deletes a temporary directory after image decoders release Windows file handles.
Future<void> deleteTempDirectory(Directory directory) async {
  if (!directory.existsSync()) return;
  try {
    PaintingBinding.instance.imageCache
      ..clear()
      ..clearLiveImages();
  } catch (_) {}
  for (var attempt = 0; attempt < 20; attempt++) {
    try {
      await directory.delete(recursive: true);
      return;
    } on PathAccessException {
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }
  }
  try {
    await directory.delete(recursive: true);
  } on PathAccessException {
    // Windows may keep decoded image files open until the test process exits.
  }
}