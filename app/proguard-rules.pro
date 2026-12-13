# MuPDF's native code looks up its Java classes, fields and constructors by name,
# and the package ships no consumer rules, so keep it whole.
-keep class com.artifex.mupdf.fitz.** { *; }
