# Runbook Operativo — RestoControl Cloud (E2)

Guía de operación en producción para los 3 servicios en **Render** (`rc-catalogo`, `rc-pedidos`, `rc-bff`) y las 2 bases de datos **PostgreSQL en Neon**.

---

## 1. Arquitectura de Despliegue

```
Cliente (HTTPS / curl / Swagger / pruebas_aceptacion)
       │  HTTPS + Bearer JWT (RS256)
       ▼
  [ rc-bff ]  (Render Web Service - Docker - Sin BD)
       ├──► [ rc-catalogo ]  ──► Neon Proyecto #1 (usuarios, productos, mesas)
       └──► [ rc-pedidos ]   ──► Neon Proyecto #2 (pedidos, detalle_pedido, pagos)
                 └──► llama vía HTTP a rc-catalogo (nunca lee su BD)
```

---

## 2. Variables de Entorno por Servicio (Render → Environment)

> **Regla de oro:** Ninguna contraseña, cadena de Neon, clave privada `.pem` o URL interna se escribe en el código ni se sube a Git.

| Variable | `rc-catalogo` | `rc-pedidos` | `rc-bff` |
| :--- | :--- | :--- | :--- |
| `RC_ENTORNO` | `prod` | `prod` | `prod` |
| `RC_DATABASE_URL` | Cadena Neon de `rc-catalogo` | Cadena Neon de `rc-pedidos` | *No aplica (sin BD)* |
| `RC_JWT_PUBLIC_KEY` | Contenido de `publica.pem` (1 línea `\n`) | Contenido de `publica.pem` (1 línea `\n`) | Contenido de `publica.pem` (1 línea `\n`) |
| `RC_JWT_PRIVATE_KEY` | *(Opcional)* Solo si usas `POST /auth/login` en App | *No aplica* | *No aplica* |
| `RC_JWT_AUDIENCE` | `restocontrol-api` | `restocontrol-api` | `restocontrol-api` |
| `RC_URL_CATALOGO` | *No aplica* | URL HTTPS de `rc-catalogo` (sin `/` final) | URL HTTPS de `rc-catalogo` (sin `/` final) |
| `RC_URL_PEDIDOS` | *No aplica* | *No aplica* | URL HTTPS de `rc-pedidos` (sin `/` final) |
| `RC_TIMEOUT_CONEXION_MS` | Por defecto | `15000` | `15000` |
| `RC_TIMEOUT_LECTURA_MS` | Por defecto | `60000` | `60000` |
| `SEED_DEMO` | `false` (`true` solo en demo) | *No aplica* | *No aplica* |
| `SEED_CLAVE` | Obligatoria (>=8 chars) si `SEED_DEMO=true`; sin valor por defecto | *No aplica* | *No aplica* |

---

## 3. Procedimiento de Despliegue

1. Verifica pruebas locales en verde (`.\gradlew.bat test`).
2. Verifica que `git status` **NO** muestre `.env` ni `.claves/`.
3. Sube a GitHub (`git push origin main`).
4. **Orden de creación / actualización en Render:**
   - **Paso A:** Despliega `rc-catalogo` y `rc-pedidos` (ambos tipo **Web Service · Docker** en región **Virginia US East**, usando `./Dockerfile.catalogo` y `./Dockerfile.pedidos`, Health Check Path: `/health/ready`).
   - **Paso B:** Espera a que ambos estén en estado verde **Live** y copia sus URLs HTTPS.
   - **Paso C:** Configura `RC_URL_CATALOGO` en `rc-pedidos` y ambas URLs en `rc-bff` (`./Dockerfile.bff`, Health Check Path: `/health/live`).

---

## 4. Reinicio, Cambios y Reversión (Rollback)

* **Desplegar un cambio:** `git push origin main` dispara el Auto-Deploy de Render automáticamente.
* **Cambiar una variable:** Ve a **Environment → Edit → Save Changes**. Render redesplegará el servicio automáticamente con el nuevo valor.
* **Reiniciar servicio:** En Render → **Manual Deploy → Restart** (los datos persisten en Neon).
* **Revertir (Rollback):**
  - **Código:** En la pestaña **Deploys** de Render, selecciona un deploy estable anterior y pulsa **Rollback to this deploy**.
  - **Base de datos:** En la consola de **Neon**, usa **Branches / Restore (Point-in-time)** para recuperar un estado anterior sin afectar el historial.

---

## 5. Calentamiento antes de la Sustentación

Los servicios gratuitos de Render se duermen tras 15 min sin tráfico (~1 min en despertar) y Neon se suspende tras 5 min de inactividad.

Antes de sustentar, ejecuta **una sola vez** (nunca en bucle para no agotar las 750h/mes de Render ni las 100h de cómputo de Neon):

```powershell
.\tools\calentar.ps1 `
  -Catalogo "https://rc-catalogo-xxxx.onrender.com" `
  -Pedidos  "https://rc-pedidos-xxxx.onrender.com" `
  -Bff      "https://rc-bff-xxxx.onrender.com"
```

---

## 6. Probar sin tocar Producción

* **Pruebas locales automáticas (H2 PostgreSQL mode):** `.\gradlew.bat test`
* **Pruebas contra PostgreSQL real:** Crea una **Branch** temporal en Neon y pasa su cadena en `RC_DATABASE_URL`, nunca apuntes pruebas destructivas a la rama `main` de producción.
