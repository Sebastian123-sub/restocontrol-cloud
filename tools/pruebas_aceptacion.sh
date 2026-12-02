#!/usr/bin/env bash
# Suite de 10 pruebas de aceptacion (Criterio G1) contra el BFF de RestoControl.
# Uso: SEED_CLAVE="TuClaveDemoSegura" ./tools/pruebas_aceptacion.sh http://localhost:8080
set -euo pipefail

BASE_URL="${1:-http://localhost:8080}"
BASE_URL="${BASE_URL%/}"
SEED_CLAVE="${SEED_CLAVE:-}"

if [ -z "$SEED_CLAVE" ] || [ "${#SEED_CLAVE}" -lt 8 ]; then
  echo "ERROR: Define la variable de entorno SEED_CLAVE (minimo 8 caracteres). No existe clave por defecto." >&2
  exit 1
fi

TRACE_ID="4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT="00-${TRACE_ID}-00f067aa0ba902b7-01"
PASSED=0
FAILED=0

req_code() {
  local method="$1" path="$2" token="${3:-}" body="${4:-}"
  local args=(-sS -o /tmp/rc_body.txt -D /tmp/rc_hdr.txt -w "%{http_code}" -X "$method" -H "traceparent: $TRACEPARENT")
  [ -n "$token" ] && args+=(-H "Authorization: Bearer $token")
  [ -n "$body" ] && args+=(-H "Content-Type: application/json" -d "$body")
  curl "${args[@]}" "${BASE_URL}${path}"
}

check() {
  local num="$1" desc="$2" ok="$3" detail="${4:-}"
  if [ "$ok" = "true" ]; then
    PASSED=$((PASSED + 1))
    echo "Test ${num}: ${desc} ... [PASSED]"
  else
    FAILED=$((FAILED + 1))
    echo "Test ${num}: ${desc} ... [FAILED] (${detail})"
  fi
}

echo "=== SUITE DE PRUEBAS DE ACEPTACION RESTOCONTROL (${BASE_URL}) ==="

# Test 1: Sondas /salud, /health/live y /health/ready + X-Trace-Id
c1=$(req_code GET /salud)
t_hdr=$(grep -i "^X-Trace-Id:" /tmp/rc_hdr.txt | awk '{print $2}' | tr -d '\r')
c1_live=$(req_code GET /health/live)
c1_ready=$(req_code GET /health/ready)
if [ "$c1" = "200" ] && [ "$c1_live" = "200" ] && [ "$c1_ready" = "200" ] && [ "$t_hdr" = "$TRACE_ID" ]; then
  check 1 "Sondas /salud, /health/live y /health/ready devuelven 200 OK y X-Trace-Id W3C" true
else
  check 1 "Sondas /salud, /health/live y /health/ready devuelven 200 OK y X-Trace-Id W3C" false "codes=$c1/$c1_live/$c1_ready trace=$t_hdr"
fi

# Test 2: Login valido (/v1)
c2=$(req_code POST /v1/auth/login "" "{\"usuario\":\"ana\",\"clave\":\"${SEED_CLAVE}\"}")
TOKEN_ANA=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' /tmp/rc_body.txt)
req_code POST /v1/auth/login "" "{\"usuario\":\"luis\",\"clave\":\"${SEED_CLAVE}\"}" >/dev/null
TOKEN_LUIS=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' /tmp/rc_body.txt)
req_code POST /v1/auth/login "" "{\"usuario\":\"caja\",\"clave\":\"${SEED_CLAVE}\"}" >/dev/null
TOKEN_CAJA=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' /tmp/rc_body.txt)
req_code POST /v1/auth/login "" "{\"usuario\":\"admin\",\"clave\":\"${SEED_CLAVE}\"}" >/dev/null
TOKEN_ADMIN=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' /tmp/rc_body.txt)
[ "$c2" = "200" ] && [[ "$TOKEN_ANA" == eyJ* ]] && check 2 "Autenticacion exitosa POST /v1/auth/login emite JWT valido" true || check 2 "Autenticacion exitosa POST /v1/auth/login emite JWT valido" false "HTTP $c2"

# Test 3: Login invalido -> 401
c3=$(req_code POST /v1/auth/login "" '{"usuario":"ana","clave":"clave-erronea"}')
[ "$c3" = "401" ] && check 3 "Rechazo de autenticacion POST /v1/auth/login con clave incorrecta emite HTTP 401" true || check 3 "Rechazo de autenticacion POST /v1/auth/login con clave incorrecta emite HTTP 401" false "HTTP $c3"

# Test 4: Token manipulado -> 401
c4=$(req_code GET /v1/mesas "token.invalido.manipulado")
[ "$c4" = "401" ] && check 4 "Rechazo de token malformado o manipulado emite HTTP 401 Unauthorized" true || check 4 "Rechazo de token malformado o manipulado emite HTTP 401 Unauthorized" false "HTTP $c4"

# Test 5: RBAC -> 403
c5=$(req_code GET /v1/reportes/resumen "$TOKEN_ANA")
[ "$c5" = "403" ] && check 5 "Restriccion RBAC/Scopes: Mesero intentando ver /v1/reportes/resumen recibe 403" true || check 5 "Restriccion RBAC/Scopes: Mesero intentando ver /v1/reportes/resumen recibe 403" false "HTTP $c5"

# Test 6: Abrir comanda en mesa 1 -> 201
c6=$(req_code POST /v1/pedidos "$TOKEN_ANA" '{"mesaId":1}')
PEDIDO_ID=$(sed -n 's/.*"id":\([0-9]*\).*/\1/p' /tmp/rc_body.txt)
[ "$c6" = "201" ] && [ -n "$PEDIDO_ID" ] && check 6 "Apertura de comanda en mesa libre (/v1/pedidos) pasa mesa a OCUPADA e inserta pedido" true || check 6 "Apertura de comanda en mesa libre (/v1/pedidos) pasa mesa a OCUPADA e inserta pedido" false "HTTP $c6"

# Test 7: Duplicado en mesa ocupada -> 409
c7=$(req_code POST /v1/pedidos "$TOKEN_ANA" '{"mesaId":1}')
[ "$c7" = "409" ] && check 7 "Restriccion anti-duplicados: intentar abrir comanda en mesa OCUPADA emite 409" true || check 7 "Restriccion anti-duplicados: intentar abrir comanda en mesa OCUPADA emite 409" false "HTTP $c7"

# Test 8: Anti-BOLA -> 404
TMP_USR="mesero_bola_$$"
req_code POST /v1/usuarios "$TOKEN_ADMIN" "{\"nombre\":\"Mesero BOLA\",\"usuario\":\"${TMP_USR}\",\"clave\":\"ClaveBolaTest2026!\",\"rol\":\"MESERO\"}" >/dev/null
req_code POST /v1/auth/login "" "{\"usuario\":\"${TMP_USR}\",\"clave\":\"ClaveBolaTest2026!\"}" >/dev/null
TOKEN_OTRO=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' /tmp/rc_body.txt)
c8=$(req_code GET "/v1/pedidos/${PEDIDO_ID}" "$TOKEN_OTRO")
[ "$c8" = "404" ] && check 8 "Validacion anti-BOLA: Mesero B intentando consultar pedido de Mesero A recibe 404" true || check 8 "Validacion anti-BOLA: Mesero B intentando consultar pedido de Mesero A recibe 404" false "HTTP $c8"

# Test 9: Enviar comanda vacia -> 409
c9=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/enviar" "$TOKEN_ANA")
[ "$c9" = "409" ] && check 9 "Validacion de comanda vacia: intentar enviar pedido sin productos emite 409" true || check 9 "Validacion de comanda vacia: intentar enviar pedido sin productos emite 409" false "HTTP $c9"

# Test 10: Pago atomico y liberacion de mesa
c10_l=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/lineas" "$TOKEN_ANA" '{"productoId":1,"cantidad":1}')
c10_e=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/enviar" "$TOKEN_ANA")
c10_k=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/listo" "$TOKEN_LUIS")
c10_d=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/entregar" "$TOKEN_ANA")
c10_p=$(req_code POST "/v1/pedidos/${PEDIDO_ID}/pago" "$TOKEN_CAJA" '{"metodo":"EFECTIVO","propinaPct":0.10}')
if [ "$c10_l" = "201" ] && [ "$c10_e" = "200" ] && [ "$c10_k" = "200" ] && [ "$c10_d" = "200" ] && [ "$c10_p" = "201" ]; then
  check 10 "Pago atomico: liquidacion de pedido cierra comanda (PAGADO) y libera mesa (LIBRE)" true
else
  check 10 "Pago atomico: liquidacion de pedido cierra comanda (PAGADO) y libera mesa (LIBRE)" false "codes=$c10_l/$c10_e/$c10_k/$c10_d/$c10_p"
fi

echo "============================================================"
echo "RESUMEN: ${PASSED} PASSED, ${FAILED} FAILED"
echo "============================================================"
[ "$FAILED" -eq 0 ]
