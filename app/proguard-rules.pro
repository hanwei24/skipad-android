-keep class com.littlesauce.skipad.SkipAdService { *; }
-keepclassmembers class * extends android.accessibilityservice.AccessibilityService { *; }

# 自测页是用 Class.forName 反射找的（MainActivity.onSelfTest / onGestureTest、
# SimRunner、SkipAdService 判断是不是自测场景）。R8 看不见静态引用，
# 会把类删掉、只留 Manifest 里的声明 —— 一 am start 就 ClassNotFoundException 崩。
# 显式保留这两个页面，顺便保证「纯净版也能做全面模拟」这个定位成立。
-keep class com.littlesauce.skipad.AdTestActivity { *; }
-keep class com.littlesauce.skipad.GestureProbeActivity { *; }
