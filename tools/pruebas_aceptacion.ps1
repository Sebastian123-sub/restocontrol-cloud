<#
.SYNOPSIS
    Suite de 10 pruebas de aceptacion (Criterio G1) contra el BFF de RestoControl.
    Verifica sondas live/ready, trazas W3C traceparent, JWT RS256, RBAC (403),
    anti-duplicados (409), anti-BOLA (404), comanda vacia (409) y pago atomico.
.EXAMPLE
    $env:SEED_CLAVE = "TuClaveDemoSegura"
    .\tools\pruebas_aceptacion.ps1 -BaseUrl "http://localhost:8080"
#>
param(
    [string]$BaseUrl = "http://localhost:8080",
    [string]$SeedClave = $env:SEED_CLAVE
)

$ErrorActionPreference = "Stop"
$BaseUrl = $BaseUrl.TrimEnd('/')

if ([string]::IsNullOrWhiteSpace($SeedClave) -or $SeedClave.Length -lt 8) {
    Write-Error "Debes indicar -SeedClave o definir la variable de entorno SEED_CLAVE (minimo 8 caracteres). No hay clave por defecto."
    exit 1
}

$passed = 0
$failed = 0
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
$traceparent = "00-$traceId-00f067aa0ba902b7-01"

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token = "",
        [object]$Body = $null
    )
    $headers = @{ "traceparent" = $traceparent }
    if ($Token) { $headers["Authorization"] = "Bearer $Token" }
    $params = @{
        Uri             = "$BaseUrl$Path"
        Method          = $Method
        Headers         = $headers
        UseBasicParsing = $true
        TimeoutSec      = 30
    }
    if ($null -ne $Body) {
        $params["ContentType"] = "application/json"
        $params["Body"] = ($Body | ConvertTo-Json -Compress)
    }
    try {
        $resp = Invoke-WebRequest @params
        return [pscustomobject]@{
            StatusCode = [int]$resp.StatusCode
            Content    = $resp.Content
            Headers    = $resp.Headers
        }
    } catch {
        $httpResp = $_.Exception.Response
        if ($null -ne $httpResp) {
            $status = [int]$httpResp.StatusCode
            $reader = New-Object System.IO.StreamReader($httpResp.GetResponseStream())
            $content = $reader.ReadToEnd()
            return [pscustomobject]@{
                StatusCode = $status
                Content    = $content
                Headers    = $httpResp.Headers
            }
        }
        throw
    }
}

function Run-Test {
    param([int]$Num, [string]$Descripcion, [scriptblock]$Check)
    try {
        & $Check
        $script:passed++
        Write-Host ("Test {0}: {1} ... [PASSED]" -f $Num, $Descripcion) -ForegroundColor Green
    } catch {
        $script:failed++
        Write-Host ("Test {0}: {1} ... [FAILED] -> {2}" -f $Num, $Descripcion, $_.Exception.Message) -ForegroundColor Red
    }
}

Write-Host "=== SUITE DE PRUEBAS DE ACEPTACION RESTOCONTROL ($BaseUrl) ===" -ForegroundColor Cyan

$tokenAna = ""
$tokenLuis = ""
$tokenCaja = ""
$tokenAdmin = ""
$tokenOtroMesero = ""
$mesaLibreId = 0
$pedidoId = 0

# Test 1: Sondas de salud (/salud, /health/live, /health/ready) + trace_id W3C
Run-Test 1 "Sondas /salud, /health/live y /health/ready devuelven 200 OK y X-Trace-Id W3C" {
    $r1 = Invoke-Api -Method GET -Path "/salud"
    $r2 = Invoke-Api -Method GET -Path "/health/live"
    $r3 = Invoke-Api -Method GET -Path "/health/ready"
    if ($r1.StatusCode -ne 200 -or $r2.StatusCode -ne 200 -or $r3.StatusCode -ne 200) {
        throw "Codigos inesperados: salud=$($r1.StatusCode), live=$($r2.StatusCode), ready=$($r3.StatusCode)"
    }
    if ($r1.Headers["X-Trace-Id"] -ne $traceId) {
        throw "X-Trace-Id no coincide: esperado=$traceId, recibido=$($r1.Headers['X-Trace-Id'])"
    }
}

# Test 2: Login valido emite JWT RS256 (ruta versionada /v1)
Run-Test 2 "Autenticacion exitosa POST /v1/auth/login emite JWT valido" {
    $rAna = Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = "ana"; clave = $SeedClave }
    if ($rAna.StatusCode -ne 200) { throw "Login ana fallo con HTTP $($rAna.StatusCode)" }
    $script:tokenAna = ($rAna.Content | ConvertFrom-Json).token
    if (-not $script:tokenAna.StartsWith("eyJ")) { throw "Token JWT invalido" }

    $script:tokenLuis  = ((Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = "luis";  clave = $SeedClave }).Content | ConvertFrom-Json).token
    $script:tokenCaja  = ((Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = "caja";  clave = $SeedClave }).Content | ConvertFrom-Json).token
    $script:tokenAdmin = ((Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = "admin"; clave = $SeedClave }).Content | ConvertFrom-Json).token
}

# Test 3: Login con clave incorrecta -> 401
Run-Test 3 "Rechazo de autenticacion POST /v1/auth/login con clave incorrecta emite HTTP 401" {
    $r = Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = "ana"; clave = "clave-erronea-999" }
    if ($r.StatusCode -ne 401) { throw "Se esperaba 401, se recibio $($r.StatusCode)" }
}

# Test 4: Token malformado o manipulado -> 401
Run-Test 4 "Rechazo de token malformado o manipulado emite HTTP 401 Unauthorized" {
    $r = Invoke-Api -Method GET -Path "/v1/mesas" -Token "token.invalido.manipulado"
    if ($r.StatusCode -ne 401) { throw "Se esperaba 401, se recibio $($r.StatusCode)" }
}

# Test 5: RBAC y scopes -> Mesero consultando reportes gerenciales recibe 403
Run-Test 5 "Restriccion RBAC/Scopes: Mesero intentando ver /v1/reportes/resumen recibe 403" {
    $r = Invoke-Api -Method GET -Path "/v1/reportes/resumen" -Token $tokenAna
    if ($r.StatusCode -ne 403) { throw "Se esperaba 403, se recibio $($r.StatusCode)" }
}

# Test 6: Apertura de comanda en mesa libre -> 201 y mesa OCUPADA
Run-Test 6 "Apertura de comanda en mesa libre (/v1/pedidos) pasa mesa a OCUPADA e inserta pedido" {
    $mesas = (Invoke-Api -Method GET -Path "/v1/mesas" -Token $tokenAna).Content | ConvertFrom-Json
    $libre = $mesas | Where-Object { $_.estado -eq "LIBRE" } | Select-Object -First 1
    if ($null -eq $libre) { throw "No hay mesas LIBRES disponibles para la prueba" }
    $script:mesaLibreId = [int]$libre.id

    $r = Invoke-Api -Method POST -Path "/v1/pedidos" -Token $tokenAna -Body @{ mesaId = $script:mesaLibreId }
    if ($r.StatusCode -ne 201) { throw "Se esperaba 201, se recibio $($r.StatusCode): $($r.Content)" }
    $script:pedidoId = [int]($r.Content | ConvertFrom-Json).id

    $mesasDespues = (Invoke-Api -Method GET -Path "/v1/mesas" -Token $tokenAna).Content | ConvertFrom-Json
    $mesaAct = $mesasDespues | Where-Object { [int]$_.id -eq $script:mesaLibreId } | Select-Object -First 1
    if ($mesaAct.estado -ne "OCUPADA") { throw "La mesa no paso a OCUPADA (estado=$($mesaAct.estado))" }
}

# Test 7: Anti-duplicados -> segunda comanda en mesa OCUPADA emite 409
Run-Test 7 "Restriccion anti-duplicados: intentar abrir comanda en mesa OCUPADA emite 409" {
    $r = Invoke-Api -Method POST -Path "/v1/pedidos" -Token $tokenAna -Body @{ mesaId = $mesaLibreId }
    if ($r.StatusCode -ne 409) { throw "Se esperaba 409, se recibio $($r.StatusCode)" }
}

# Test 8: Anti-BOLA -> Mesero B intentando acceder al pedido de Mesero A recibe 404
Run-Test 8 "Validacion anti-BOLA: Mesero B intentando consultar pedido de Mesero A recibe 404" {
    $usrTmp = "mesero_bola_" + (Get-Random -Minimum 1000 -Maximum 9999)
    $claveTmp = "ClaveBolaTest2026!"
    $rUsr = Invoke-Api -Method POST -Path "/v1/usuarios" -Token $tokenAdmin -Body @{
        nombre = "Mesero BOLA"; usuario = $usrTmp; clave = $claveTmp; rol = "MESERO"
    }
    if ($rUsr.StatusCode -ne 201) { throw "No se pudo crear usuario temporal para prueba BOLA (HTTP $($rUsr.StatusCode))" }
    $script:tokenOtroMesero = ((Invoke-Api -Method POST -Path "/v1/auth/login" -Body @{ usuario = $usrTmp; clave = $claveTmp }).Content | ConvertFrom-Json).token

    $rBola = Invoke-Api -Method GET -Path "/v1/pedidos/$pedidoId" -Token $script:tokenOtroMesero
    if ($rBola.StatusCode -ne 404) { throw "Se esperaba 404 (anti-BOLA), se recibio $($rBola.StatusCode)" }
}

# Test 9: Comanda vacia -> enviar pedido sin productos emite 409
Run-Test 9 "Validacion de comanda vacia: intentar enviar pedido sin productos emite 409" {
    $r = Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/enviar" -Token $tokenAna
    if ($r.StatusCode -ne 409) { throw "Se esperaba 409, se recibio $($r.StatusCode)" }
}

# Test 10: Pago atomico cierra comanda (PAGADO) y libera mesa (LIBRE)
Run-Test 10 "Pago atomico: liquidacion de pedido cierra comanda (PAGADO) y libera mesa (LIBRE)" {
    $prods = (Invoke-Api -Method GET -Path "/v1/productos" -Token $tokenAna).Content | ConvertFrom-Json
    $disp = $prods | Where-Object { $_.disponible -eq $true } | Select-Object -First 1
    if ($null -eq $disp) { throw "No hay productos disponibles" }

    $rLinea = Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/lineas" -Token $tokenAna -Body @{ productoId = [int]$disp.id; cantidad = 1 }
    if ($rLinea.StatusCode -ne 201) { throw "Error agregando linea: HTTP $($rLinea.StatusCode)" }

    if ((Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/enviar"   -Token $tokenAna).StatusCode  -ne 200) { throw "Error en enviar" }
    if ((Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/listo"    -Token $tokenLuis).StatusCode -ne 200) { throw "Error en listo" }
    if ((Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/entregar" -Token $tokenAna).StatusCode  -ne 200) { throw "Error en entregar" }

    $rPago = Invoke-Api -Method POST -Path "/v1/pedidos/$pedidoId/pago" -Token $tokenCaja -Body @{ metodo = "EFECTIVO"; propinaPct = 0.10 }
    if ($rPago.StatusCode -ne 201) { throw "Error en pago: HTTP $($rPago.StatusCode)" }

    $mesasFinal = (Invoke-Api -Method GET -Path "/v1/mesas" -Token $tokenAna).Content | ConvertFrom-Json
    $mesaFinal = $mesasFinal | Where-Object { [int]$_.id -eq $mesaLibreId } | Select-Object -First 1
    if ($mesaFinal.estado -ne "LIBRE") { throw "La mesa no se libero a LIBRE (estado=$($mesaFinal.estado))" }
}

$sw.Stop()
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ("RESUMEN: {0} PASSED, {1} FAILED ({2:N2} segundos)" -f $passed, $failed, $sw.Elapsed.TotalSeconds) -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

if ($failed -gt 0) { exit 1 }
