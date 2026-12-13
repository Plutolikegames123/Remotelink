export function getDirectApkUrl(): string {
  if (
    typeof window !== 'undefined' &&
    window.location.hostname.endsWith('github.io')
  ) {
    return './RemoteLink-Host.apk';
  }
  return 'https://plutolikegames123.github.io/Remotelink/RemoteLink-Host.apk';
}
