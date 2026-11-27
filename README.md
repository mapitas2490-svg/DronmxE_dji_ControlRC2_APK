# dronmxE — Versión 2.1 (DJI RC 2 Nativo + MTP Bridge)

[![Version](https://img.shields.io/badge/version-2.1-blue.svg)](https://github.com/mapitas2490-svg/DronmxE_dji_ControlRC2_APK)
[![DJI RC 2](https://img.shields.io/badge/DJI-RC%202%20Compatible-green.svg)](https://github.com/mapitas2490-svg/DronmxE_dji_ControlRC2_APK)
[![WPML](https://img.shields.io/badge/WPML-1.0.6%20Native-orange.svg)](https://github.com/mapitas2490-svg/DronmxE_dji_ControlRC2_APK)

Aplicación Android para planeación fotogramétrica, importación de KML/KMZ (Polígono, Línea y Punto) y transferencia/sobreescritura directa de misiones **DJI WPML 1.0.6** tanto **dentro del control DJI RC 2** (vía SAF `DocumentsContract`) como desde teléfono/tablet por **USB OTG (MTP)**.

---

## 🚀 Novedades de la Versión 2.1 (Noviembre 2026)
1. **Acceso Directo SAF en DJI RC 2 (`Rc2SafStorage.java`)**: Botón `🔓 DJI Fly` para autorizar `Android/data/dji.go.v5/files/waypoint` en Android 11 sin root ni PC, leyendo todas las ranuras reales y sobrescribiendo `<GUID>/<GUID>.kmz`.
2. **Miniaturas Automáticas en RC 2 (`Rc2PreviewGenerator.java`)**: Generación 100% offline de vistas previas JPEG 800×480 con trayectoria real, nombre de misión, WP y fecha en la ruta exacta `waypoint/map_preview/<GUID>/<GUID>.jpg` (preservando `image/ShotSnap.json`).
3. **Importación Inteligente de KML/KMZ**: Conserva el nombre original del archivo KML y diferencia automáticamente entre **Polígono (`Area`)**, **Línea (`Lineal`)**, **Punto único (Órbita 3D 50 m)** y **múltiples Puntos (`Lineal`)**.
4. **Vuelos en Líneas Limpias + Alerta >130 WP**: Solo 2 waypoints por pasada con disparo continuo por distancia (`multipleDistance`) en WPML 1.0.6 (`droneEnumValue=91`, RTH nativo) y alerta visual sin recortar waypoints al superar 130 WP.
5. **UI Estable y Compacta para RC 2**: Eliminado el bucle de refresco cada 2.5 s, filtro del módem interno C5 (`PID 0x1020`), tipografía optimizada para pantalla de 5.5" y fusión automática de misiones del Planificador en *Misiones Locales*.
6. **Suite de Simulación RC 2 (`Rc2SimulationTest.java`)**: Pruebas unitarias end-to-end verificando escaneo de ranuras, KML con nombre, Pure DJI KMZ y generación de `map_preview/<GUID>/<GUID>.jpg`.

Consulte [DOCUMENTACION_V2.md](DOCUMENTACION_V2.md) y [docs/documentacion_tecnica_dronmxE.html](docs/documentacion_tecnica_dronmxE.html) para la documentación técnica completa.

---

## 📱 APK Compilada (Lista para Instalar)
- [apk/dronmxE.apk](apk/dronmxE.apk) (v2.1 — sin misiones precargadas, 100% limpia)

---

## 🔄 Compilación y Pruebas
```bash
./gradlew testDebugUnitTest assembleDebug
```
