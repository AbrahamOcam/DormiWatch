# DormiWatch — Alarma Inteligente de Sueño
# Samsung Galaxy Watch 7 · One UI 8.0 Watch · Wear OS 6 · Android 16 (API 36)

## Compilación e instalación por ADB Wi-Fi

1. En el Galaxy Watch 7 (One UI 8.0 Watch) ve a: Ajustes > Acerca del reloj > Información de software y toca 7 veces en "Número de compilación".
2. En Opciones de desarrollador activa "Depuración ADB" y luego "Depuración inalámbrica" (en la misma red Wi-Fi que tu PC).
3. Toca "Emparejar nuevo dispositivo" en el reloj y ejecuta en tu PC:
   adb pair <IP_RELOJ>:<PUERTO_EMPAREJAMIENTO>
4. Conecta usando el puerto principal de Depuración inalámbrica:
   adb connect <IP_RELOJ>:<PUERTO_CONEXION>
5. Compila e instala (requiere Android SDK 36 y AGP 8.9+):
   ./gradlew assembleDebug
   adb -s <IP_RELOJ>:<PUERTO_CONEXION> install -r app/build/outputs/apk/debug/app-debug.apk
6. Permisos granulares de salud en Android 16 (API 36):
   adb -s <IP_RELOJ>:<PUERTO_CONEXION> shell pm grant com.sleepwake.wear android.permission.health.READ_HEART_RATE
   adb -s <IP_RELOJ>:<PUERTO_CONEXION> shell pm grant com.sleepwake.wear android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND
   adb -s <IP_RELOJ>:<PUERTO_CONEXION> shell pm grant com.sleepwake.wear android.permission.ACTIVITY_RECOGNITION
