# Afinador Apocalíptico

Aplicación Android nativa en Kotlin, sin WebView ni biblioteca de afinador externa. El gráfico presenta las 12 notas cromáticas, estima la altura del sonido capturado por el micrófono y desplaza una estela de color que se desvanece con el tiempo.

## Requisitos

- Android Studio con Android SDK Platform 35 y Build Tools 35.0.0.
- JDK 17 o posterior (Android Studio incluye uno).
- Un dispositivo Android con micrófono.

Abre esta carpeta en Android Studio y ejecuta la configuración `app`. La app solicitará permiso de micrófono al iniciar la afinación. El acceso se detiene cuando la app pasa a segundo plano.

## Cómo funciona

La captura usa `AudioRecord` a 22.05 kHz. Una autocorrelación normalizada estima la frecuencia fundamental y la convierte a nota MIDI; `PitchGraphView` coloca cada muestra en una de las 12 filas y conserva hasta 12 segundos de traza. La desviación vertical se amplía visualmente para hacer más visibles las oscilaciones sin alterar la nota calculada. La lectura indica si el tono está bajo o alto respecto a la nota cromática más cercana; el verde marca una desviación de hasta 5 cents. Se conserva la última detección durante un máximo de 2 segundos ante pérdidas breves de señal.
