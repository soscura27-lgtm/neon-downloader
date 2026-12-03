# Neon Downloader — memoria del proyecto

Reglas permanentes pedidas por el dueño del proyecto. Valen para cualquier sesión y cualquier tarea.

## Compilación: solo en GitHub
- **La app se compila únicamente en GitHub Actions** (`.github/workflows/build-apk.yml`). No usar
  Bitrise ni ningún otro servicio de CI, y no proponer compilar en otro sitio.
- Cada push compila el APK (`githubRelease`, arm64-v8a) y lo publica en Releases del repositorio:
  `apk-main` (marcada como Latest) para `main` y `apk-<rama>` (pre-release) para las demás ramas.
  Enlace fijo de la última versión de `main`:
  `https://github.com/soscura27-lgtm/neon-downloader/releases/latest/download/NeonDownloader.apk`.
- `main` es la versión estable que instala el dueño (el enlace fijo de arriba). Permiso permanente del
  dueño (03-12-2026): cada cambio se compila primero en la rama de la sesión y, en cuanto está verificado
  (compilación correcta en Actions y APK con la firma estable), pasa a `main` sin volver a preguntar.
  Lo que no compile o no se haya podido verificar no pasa a `main`. Nunca forzar `main`: si tiene
  commits que la rama no tiene, se fusionan primero en la rama y se vuelve a compilar.
- Para comprobar que un cambio compila: push a la rama de trabajo y revisar la ejecución en la
  pestaña Actions (herramientas de GitHub). Para recompilar sin cambios: "Run workflow" del mismo flujo.
- `.github/workflows/probar-letras.yml` no compila: comprueba que YouTube Music y LRCLIB siguen
  respondiendo como espera la app (se ejecuta cuando cambia `scripts/ci/probar_letras.py` o a mano).
- Firma estable: la clave personal está cifrada en `scripts/ci/neon-signing.env.enc` y se descifra con
  el secreto del repositorio `NEON_FIRMA` (`scripts/ci/prepare_signing.sh`). Certificado SHA-256
  `3A:FC:3F:64:…:21:FA:54`. El repositorio es público: nunca subir claves ni contraseñas legibles, ni
  escribir la contraseña de `NEON_FIRMA` en ningún archivo del repositorio.
- Bitrise ya no guarda la clave ni compila la app (su configuración se vació el 16-11-2026); el dueño
  tiene un respaldo privado de la clave.

## Proyecto
- Fork personal de YTDLnis v1.9.1.1 (GPL-3.0) con tema Neon Space; paquete `com.diego.neondownloader`.
- Textos de la app, comentarios del código y mensajes de commit en español.
- Los mensajes de commit se ven dentro de la app ("Versión y novedades", generado por
  `scripts/ci/changelog.py`): el título debe decir en lenguaje claro qué cambia para quien usa la app.
- Versión = `1.9.1.1.<número de compilación de GitHub Actions>`; el versionCode sube solo en cada compilación.
- Cada cambio propio se resume en `CHANGES.md` (aviso de modificación de la GPL) y, si se nota al
  usarla, en `README.md`.
- Explorar (YouTube, películas y series dentro de la app):
  `app/src/main/java/com/deniscerri/ytdl/ui/explore/`.
- Letra de lo que suena (YouTube Music + LRCLIB, sigue a Explorar y a "Escuchar"):
  `app/src/main/java/com/deniscerri/ytdl/ui/lyrics/`.
