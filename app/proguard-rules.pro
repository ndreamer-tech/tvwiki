# WebView 관련 JS 인터페이스가 늘어나면 여기에 keep 규칙 추가
-keepattributes JavascriptInterface
-keep class android.webkit.** { *; }
