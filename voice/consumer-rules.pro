# libwebrtc 는 JNI 로 Java 클래스를 찾는다 — 이름을 바꾸거나 지우면 실행 중에 죽는다.
-keep class org.webrtc.** { *; }
