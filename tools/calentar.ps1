<#
.SYNOPSIS
    Calienta los 3 servicios en Render antes de la sustentación (equivalente a tools/calentar.py).
    Primero calienta los dos Core (/health/ready) y al final el BFF (/health/live).
.EXAMPLE
    .\tools\calentar.ps1 -Catalogo "https://rc-catalogo-xxxx.onrender.com" -Pedidos "https://rc-pedidos-xxxx.onrender.com" -Bff "https://rc-bff-xxxx.onrender.com"
#>
param(
    [Parameter(Mandatory = $true)][string]$Catalogo,
    [Parameter(Mandatory = $true)][string]$Pedidos,
    [Parameter(Mandatory = $true)][string]$Bff
)

function Calentar-Url($Nombre, $Url) {
    Write-Host "Calentando $Nombre -> $Url" -ForegroundColor Cyan
    for ($i = 1; $i -le 12; $i++) {
        try {
            $resp = Invoke-WebRequest -Uri $Url -Method Get -TimeoutSec 15 -UseBasicParsing
            if ($resp.StatusCode -eq 200) {
                Write-Host "  [$i/12] $Nombre respondió 200 OK!" -ForegroundColor Green
                return $true
            }
        } catch {
            Write-Host "  [$i/12] $Nombre aún despertando ($($_.Exception.Message))..." -ForegroundColor Yellow
        }
        Start-Sleep -Seconds 5
    }
    Write-Host "  $Nombre no respondió 200 tras 12 intentos." -ForegroundColor Red
    return $false
}

Calentar-Url "rc-catalogo" ($Catalogo.TrimEnd('/') + "/health/ready")
Calentar-Url "rc-pedidos"  ($Pedidos.TrimEnd('/')  + "/health/ready")
Calentar-Url "rc-bff"      ($Bff.TrimEnd('/')      + "/health/live")
