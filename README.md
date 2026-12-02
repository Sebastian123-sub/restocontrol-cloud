# RestoControl Cloud — Arquitectura de Microservicios (Kotlin / Ktor)

Sistema distribuido para gestión de restaurante con patrón **Edge Nginx + 1 BFF (2 réplicas) + 2 Servicios Core**, **2 bases de datos PostgreSQL (Neon / Docker)**, **JWT RS256**, **sondas `/salud`, `/health/live` y `/health/ready` (503)**, **Circuit Breaker con cabecera `X-Degraded`** y **logs JSON con `trace_id` (`traceparent` W3C)**.

## Estructura del Repositorio
```text
restocontrol-cloud/
├── nucleo/            # Utilidades compartidas: NeonDb, JwtRS256, Telemetria W3C JSON, Resiliencia (Circuit Breaker + Retries + Jitter), Dominio, CLI de tokens
├── catalogo-service/  # Core 1 (rc-catalogo): /auth/login, /productos, /mesas, /usuarios (PostgreSQL BD #1)
├── pedidos-service/   # Core 2 (rc-pedidos): /pedidos, cocina, pagos PDF, /reportes (PostgreSQL BD #2)
├── bff-service/       # BFF (rc-bff): punto de entrada único (/v1/*), agregación paralela, Circuit Breaker, X-Degraded y suite de 10 pruebas de aceptación
├── edge/              # Proxy inverso Nginx (rate limit + balanceo entre réplicas rc-bff-1 y rc-bff-2)
├── tools/             # Scripts ejecutables: pruebas_aceptacion.ps1, pruebas_aceptacion.sh y calentar.ps1
├── docs/              # Diagramas C4 y UML (.puml y .mmd) alineados con el código real
├── evidencias/        # Salidas reales de pruebas, sondas, trazas y resiliencia
├── gradle/ · gradlew  # Gradle Wrapper (8.14) incluido en la raíz del repositorio
├── Dockerfile.catalogo · Dockerfile.pedidos · Dockerfile.bff
├── render.yaml        # Blueprint opcional para Render
├── docker-compose.yml # Entorno local completo (Edge + 2 réplicas BFF + 2 Core + 2 Postgres)
└── RUNBOOK.md         # Guía de operación en producción (E2)
```

## Arranque y Pruebas Locales
1. Generar claves RS256 locales (guarda `.claves/privada.pem` sin subirla a Git):
   ```powershell
   .\gradlew.bat :nucleo:emitirToken --args="claves"
   ```
2. Ejecutar todas las pruebas automáticas (reglas, JWT RS256, anti-BOLA, health 503, Circuit Breaker, degradación BFF y suite completa de 10 pruebas de aceptación):
   ```powershell
   .\gradlew.bat test
   ```
3. Emitir un token RS256 para probar con `curl`:
   ```powershell
   .\gradlew.bat :nucleo:emitirToken --args="token --uid 1 --nombre Ana --rol MESERO --minutos 60"
   ```
4. Levantar todo el clúster local con Docker Compose:
   ```powershell
   Copy-Item .env.example .env
   # Edita .env: define DB_PASSWORD, RC_JWT_PUBLIC_KEY (y SEED_DEMO=true + SEED_CLAVE>=8 chars si deseas datos demo)
   docker compose up -d --build
   ```
   > **Seguridad (`SEED_CLAVE`):** No existe contraseña de demostración por defecto en el código ni en `docker-compose.yml`. Si `SEED_DEMO=true`, `SEED_CLAVE` es obligatoria (mínimo 8 caracteres).
5. Ejecutar el script de las 10 pruebas de aceptación contra el entorno levantado:
   ```powershell
   .\tools\pruebas_aceptacion.ps1 -BaseUrl "http://localhost:8080" -SeedClave "TuClaveDemoSegura2026"
   ```
   En Linux/macOS:
   ```bash
   SEED_CLAVE="TuClaveDemoSegura2026" ./tools/pruebas_aceptacion.sh http://localhost:8080
   ```

Consulta [`RUNBOOK.md`](RUNBOOK.md) para el despliegue paso a paso en **Neon** y **Render**.
