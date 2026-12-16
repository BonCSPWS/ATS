#requires -Version 7.0
param(
    [string] $DnsName = 'localhost',
    [string] $Directory = (Join-Path $PSScriptRoot 'data')
)

$ErrorActionPreference = 'Stop'
$directoryItem = New-Item -ItemType Directory -Force -Path $Directory
$certificatePath = Join-Path $directoryItem.FullName 'office-cert.pem'
$keyPath = Join-Path $directoryItem.FullName 'office.key'
if ((Test-Path -LiteralPath $certificatePath) -or (Test-Path -LiteralPath $keyPath)) {
    throw 'Сертификат или ключ уже существует. Для выпуска новой пары укажите другую папку.'
}

$rsa = [System.Security.Cryptography.RSA]::Create(3072)
try {
    $request = [System.Security.Cryptography.X509Certificates.CertificateRequest]::new(
        "CN=$DnsName", $rsa, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
        [System.Security.Cryptography.RSASignaturePadding]::Pkcs1
    )
    $san = [System.Security.Cryptography.X509Certificates.SubjectAlternativeNameBuilder]::new()
    $san.AddDnsName($DnsName)
    $request.CertificateExtensions.Add($san.Build())
    $serverAuth = [System.Security.Cryptography.OidCollection]::new()
    $serverAuth.Add([System.Security.Cryptography.Oid]::new('1.3.6.1.5.5.7.3.1')) | Out-Null
    $request.CertificateExtensions.Add(
        [System.Security.Cryptography.X509Certificates.X509EnhancedKeyUsageExtension]::new($serverAuth, $false)
    )
    $certificate = $request.CreateSelfSigned([DateTimeOffset]::UtcNow.AddMinutes(-5), [DateTimeOffset]::UtcNow.AddYears(1))
    try {
        Set-Content -LiteralPath $certificatePath -Value $certificate.ExportCertificatePem() -Encoding ascii
        Set-Content -LiteralPath $keyPath -Value $rsa.ExportPkcs8PrivateKeyPem() -Encoding ascii
    } finally {
        $certificate.Dispose()
    }
} finally {
    $rsa.Dispose()
}
Write-Output "Сертификат для клиентов: $certificatePath"
Write-Output "Закрытый ключ службы: $keyPath"
