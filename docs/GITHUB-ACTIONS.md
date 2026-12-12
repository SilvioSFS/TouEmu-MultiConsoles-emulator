# GitHub Actions e Releases

O workflow da raiz gera os três instaladores a cada push em `main` e em pull requests. Um push de tag `v*` também publica os três arquivos em **Releases → Assets**, após o sucesso de todos os builds. [Workflow](../.github/workflows/release.yml)

| Artefato | Runner | Build |
| --- | --- | --- |
| `touemu-deb` | Ubuntu | Maven, jpackage e ferramentas Debian |
| `touemu-exe` | Windows | Maven, jpackage e WiX Toolset 3 |
| `touemu-apk` | Ubuntu | SDK e NDK Android, Gradle e apksigner |

Todos os arquivos usam a versão do `pom.xml` raiz. Use uma tag correspondente, como `v0.1.0`, para identificar a publicação. Os builds pedem `contents: read`. O job de Release pede `contents: write` no YAML e usa o token do workflow. [Permissões do GITHUB_TOKEN](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#permissions)

O job Android chama o `sdkmanager` pelo caminho dentro do SDK do runner e exporta esse mesmo caminho para o Gradle e o `apksigner`. [Configuração do SDK nas imagens do GitHub Actions](https://github.com/actions/runner-images/blob/main/images/ubuntu/scripts/build/install-android-sdk.sh)

## Configurar o repositório

1. Em **Settings → Actions → General**, habilite o GitHub Actions e permita as ações usadas no workflow. Em **Workflow permissions**, selecione **Read and write permissions** se a política da organização permitir. Confirme também que o job de Release pode solicitar `contents: write`. [Configurações de Actions](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-github-actions-settings-for-a-repository)
2. Em **Settings → Secrets and variables → Actions → New repository secret**, configure os quatro Secrets para a assinatura do APK. Use uma keystore de distribuição e preserve uma cópia segura para futuras atualizações. [Secrets em Actions](https://docs.github.com/en/actions/security-for-github-actions/security-guides/using-secrets-in-github-actions) · [Assinatura Android](https://developer.android.com/studio/publish/app-signing)

| Secret | Valor |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Arquivo da keystore codificado em Base64 |
| `ANDROID_KEYSTORE_PASSWORD` | Senha da keystore |
| `ANDROID_KEY_ALIAS` | Alias da chave |
| `ANDROID_KEY_PASSWORD` | Senha da chave |

Para codificar a keystore em Linux, use `base64 -w0 caminho/da/chave.jks` em um terminal privado e copie o resultado diretamente para **New repository secret**. No PowerShell, use `[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path 'caminho/da/chave.jks').Path))`. Mantenha o binário da keystore e o Base64 fora do Git.

Em pushes com a keystore disponível, o workflow gera `touemu-<versão>-release.apk` com a chave configurada. Se a keystore estiver ausente ou o evento for um pull request, gera `touemu-<versão>-debug.apk`, assinado automaticamente, com um aviso no log. Um APK de debug serve para teste. Trocas de certificado entre builds podem exigir desinstalar o APK anterior. Se uma keystore estiver configurada e faltar algum dos outros Secrets, o job falha para indicar a configuração incompleta.

## Verificar a execução

- Em **Actions**, abra a execução de um push ou pull request e verifique os três arquivos em **Artifacts**.
- Para a primeira publicação, confira se a tag aponta para um commit que contém o POM e o workflow. Envie a tag e acompanhe o job de Release. Ao final, confirme o `.deb`, o `.exe` e o `.apk` em **Assets**.
- A publicação cria um rascunho antes do upload. Uma nova execução pode concluir um rascunho. Se a Release já estiver publicada, o job confere se os três arquivos esperados estão presentes.

```bash
git ls-tree v0.1.0 -- pom.xml .github/workflows/release.yml
git push origin v0.1.0
```

[Instaladores locais](INSTALADORES.md) · [Android](ANDROID.md)
