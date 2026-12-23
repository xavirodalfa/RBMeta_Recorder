# RBMeta Recorder

Botón en el móvil que hace una foto con las Ray-Ban Meta Gen 2.

## Compilar
1. Sube todo el contenido a la raíz del repositorio (incluida la carpeta `.github`).
2. Pestaña Actions > "Compilar APK" > al terminar, descarga `RBMeta-apk`.

## Preparar el móvil (Android 12 o superior)
1. Actualiza la app Meta AI y las gafas.
2. En Meta AI activa el Modo desarrollador (Ajustes > Información de la app > toca 5 veces el número de versión).
3. Instala el APK permitiendo apps de origen desconocido.

## Usar
Abre RBMeta, pulsa "Vincular gafas", confirma en Meta AI, vuelve y pulsa "Hacer foto".

Cada compilación se firma con una clave nueva: desinstala la versión anterior antes de instalar otra.

## Versión 2
- Grabar/parar vídeo: MP4 en Películas/RBMeta y WAV (16 kHz mono) en Música/RBMeta.
- La primera vez pide permiso de micrófono en Meta AI. El audio en streaming es una función experimental del SDK.
- Mantén la app en pantalla mientras grabas: si sales, la grabación se detiene y se guarda.

## Versión 3
- "Stream&Audio Recording": graba la reunión en WAV (Música/RBMeta) y ofrece compartirlo.
- Toca el rectángulo central para ver u ocultar el vídeo (no se guarda).
- Sigue grabando con la pantalla apagada (notificación fija).
