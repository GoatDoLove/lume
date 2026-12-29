# Monta dist\Lume-<versão>.msix para a Microsoft Store. A Store assina; por isso sai sem assinatura.
# A identidade vem do Partner Center: LUME_IDENTIDADE, LUME_EDITOR (CN=...) e LUME_EDITOR_NOME.
# Com -Testar, assina com um certificado descartável, instala, abre, fecha e remove. Só em máquina de teste.
param([switch]$Testar)
$ErrorActionPreference = "Stop"
$raiz = Split-Path $PSScriptRoot
$versao = [regex]::Match((Get-Content "$raiz\Cargo.toml" -Raw), '(?m)^version = "(.+?)"').Groups[1].Value
$nome = if ($env:LUME_IDENTIDADE) { $env:LUME_IDENTIDADE } else { "Lume.Teste" }
$editor = if ($env:LUME_EDITOR) { $env:LUME_EDITOR } else { "CN=Lume Teste" }
$mostrado = if ($env:LUME_EDITOR_NOME) { $env:LUME_EDITOR_NOME } else { "Lume" }
$sdk = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\10.*\x64\makeappx.exe" | Sort-Object { [version]$_.Directory.Parent.Name } | Select-Object -Last 1
if (!$sdk) { throw "falta o SDK do Windows" }
function Sdk($programa) { & (Join-Path $sdk.DirectoryName $programa) @args; if ($LASTEXITCODE) { throw "$programa falhou" } }

$pasta = Join-Path ([IO.Path]::GetTempPath()) "lume-msix"
if (Test-Path $pasta) { Remove-Item $pasta -Recurse }
New-Item -ItemType Directory "$pasta\img", "$raiz\dist" -Force | Out-Null
Copy-Item "$raiz\target\release\lume.exe", "$raiz\target\release\lume-rec.exe", "$raiz\installer\LICENCAS.txt" $pasta
Copy-Item "$raiz\installer\msix\img\*" "$pasta\img"
$xml = Get-Content "$raiz\installer\msix\AppxManifest.xml" -Raw -Encoding utf8
$valores = @{ "@IDENTIDADE@" = $nome; "@EDITOR@" = $editor; "@EDITOR_NOME@" = $mostrado; "@VERSAO@" = $versao }
foreach ($k in $valores.Keys) { $xml = $xml.Replace($k, [Security.SecurityElement]::Escape($valores[$k])) }
[IO.File]::WriteAllText("$pasta\AppxManifest.xml", $xml)
Push-Location $pasta
Sdk makepri.exe createconfig /cf "$pasta.priconfig.xml" /dq pt-BR /o | Out-Null
Sdk makepri.exe new /pr $pasta /cf "$pasta.priconfig.xml" /of "$pasta\resources.pri" /o | Out-Null
Pop-Location
$saida = "$raiz\dist\Lume-$versao.msix"
Sdk makeappx.exe pack /d $pasta /p $saida /o | Out-Null
"$saida pronto ($mostrado)"

if ($Testar) {
    $teste = "$pasta-teste.msix"
    Copy-Item $saida $teste
    $c = New-SelfSignedCertificate -Type Custom -Subject $editor -KeyUsage DigitalSignature -CertStoreLocation Cert:\CurrentUser\My `
        -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}")
    Export-Certificate -Cert $c -FilePath "$pasta.cer" | Out-Null
    Import-Certificate -FilePath "$pasta.cer" -CertStoreLocation Cert:\LocalMachine\TrustedPeople | Out-Null
    Sdk signtool.exe sign /fd SHA256 /sha1 $c.Thumbprint $teste | Out-Null
    Add-AppxPackage $teste
    $p = Get-AppxPackage $nome
    try {
        Start-Process "shell:AppsFolder\$($p.PackageFamilyName)!Lume"
        $janela = $null
        for ($i = 0; $i -lt 40 -and !$janela; $i++) {
            Start-Sleep -Milliseconds 500
            $janela = Get-Process lume -ErrorAction SilentlyContinue | Where-Object { $_.Path -like "$($p.InstallLocation)*" -and $_.MainWindowHandle }
        }
        if (!$janela) { throw "o app da Store não abriu" }
        "o app da Store abriu"
        $janela | Stop-Process
    } finally {
        Remove-AppxPackage $p.PackageFullName
    }
}
