# Ktor checks the JVM debugger via optional JMX classes absent from Android.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
