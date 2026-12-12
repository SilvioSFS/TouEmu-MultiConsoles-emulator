# GitHub Actions e Releases

O workflow gera artefatos para Linux, Windows e Android a cada push em `main` e em pull requests. Um push de tag `v*` publica seis arquivos em **Releases → Assets**, com um `.deb`, um `.exe` e quatro APKs de distribuição assinados. [Workflow](../.github/workflows/release.yml)

| Artefato | Runner | Build |
| --- | --- | --- |
| `touemu-deb` | Ubuntu | Maven, jpackage e ferramentas Debian |
| `touemu-exe` | Windows | Maven, jpackage e WiX Toolset 3 |
| `touemu-apk` | Ubuntu | SDK e NDK Android, Gradle e apksigner |

Todos os arquivos usam a versão do `pom.xml` raiz. Use uma tag correspondente, como `v0.1.0`, para identificar a publicação. Os builds pedem `contents: read`. O job de Release pede `contents: write` no YAML e usa o token do workflow. [Permissões do GITHUB_TOKEN](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#permissions)

O job Android chama o `sdkmanager` pelo caminho dentro do SDK do runner e exporta esse mesmo caminho para o Gradle e o `apksigner`. [Configuração do SDK nas imagens do GitHub Actions](https://github.com/actions/runner-images/blob/main/images/ubuntu/scripts/build/install-android-sdk.sh)

## Configurar o repositório

1. Em **Settings → Actions → General**, habilite o GitHub Actions e permita as ações usadas no workflow. Em **Workflow permissions**, selecione **Read and write permissions** se a política da organização permitir. Confirme também que o job de Release pode solicitar `contents: write`. [Configurações de Actions](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-github-actions-settings-for-a-repository)
2. Se ainda precisar de uma chave, crie a keystore fora do Git com `keytool -genkeypair -storetype JKS -keystore touemu-release.jks -alias touemu -keyalg RSA -keysize 3072 -validity 10000`, a partir de uma pasta externa ao projeto. Preserve uma cópia segura para futuras atualizações. [Assinatura Android](https://developer.android.com/studio/publish/app-signing)
3. Em **Settings → Environments → TouEmu → Environment secrets**, adicione os quatro Secrets abaixo. O job **Gerar APK** usa o Environment `TouEmu`. [Secrets de ambiente no GitHub Actions](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)

| Secret | Valor |
| --- | --- |
| `KEYSTORE_BASE64` | Arquivo da keystore codificado em Base64 |
| `KEYSTORE_PASSWORD` | Senha da keystore |
| `KEY_ALIAS` | Alias da chave |
| `KEY_PASSWORD` | Senha da chave |

Para codificar a keystore em Linux, use `base64 -w0 caminho/da/chave.jks` em um terminal privado e copie o resultado diretamente para **New repository secret**. No PowerShell, use `[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path 'caminho/da/chave.jks').Path))`. Mantenha o binário da keystore e o Base64 fora do Git.

Tags `v*` exigem os quatro Secrets. O job falha se faltar qualquer um deles, antes de gerar os APKs. Com a assinatura configurada, pushes geram `touemu-<versão>-<arquitetura>-release.apk` para `arm64-v8a`, `armeabi-v7a`, `x86_64` e `universal`. Pull requests e pushes comuns sem Secrets geram o artefato `touemu-<versão>-universal-debug.apk`, com assinatura de desenvolvimento e aviso no log. Para migrar uma configuração anterior com nomes `ANDROID_*`, cadastre os valores existentes com os nomes da tabela para manter a mesma chave.

## Verificar a execução

- Em **Actions**, abra a execução de um push ou pull request e confira os artefatos `touemu-deb`, `touemu-exe` e `touemu-apk`.
- Para a primeira publicação, confira se a tag aponta para um commit que contém o POM e o workflow. Envie a tag e acompanhe o job de Release. Ao final, confira o `.deb`, o `.exe` e os quatro APKs assinados em **Assets**.
- A publicação cria um rascunho antes do upload. Uma nova execução pode concluir um rascunho. Se a Release já estiver publicada, o job confere se os seis arquivos esperados estão presentes.

```bash
git ls-tree v0.1.0 -- pom.xml .github/workflows/release.yml
git push origin v0.1.0
```

[Instaladores locais](INSTALADORES.md) · [Android](ANDROID.md)
