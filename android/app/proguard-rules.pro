# UniFFI + JNA keep rules so R8 does not strip native bridge types.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn java.awt.**
-keep class uniffi.** { *; }
-keep class * implements uniffi.** { *; }

# Keep Eclipse Paho MQTT reflection-loaded classes.
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**
