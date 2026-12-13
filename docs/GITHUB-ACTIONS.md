# GitHub Actions e Releases

Para lançar uma versão, faça **Commit to main** e **Push origin** no GitHub Desktop. O Actions calcula a versão pelos commits desde a maior tag estável `vX.Y.Z`, compila os três instaladores e publica a nova Release marcada como **Latest**. A tag é criada automaticamente no commit compilado. [Workflow](../.github/workflows/release.yml) · [GitHub Desktop](https://docs.github.com/en/desktop/making-changes-in-a-branch/committing-and-reviewing-changes-to-your-project-in-github-desktop)

## Como os commits definem a versão

| Commit desde a última tag | Exemplo a partir de `v1.2.3` |
| --- | --- |
| `fix:`, `perf:` ou `refactor:` | `v1.2.4` |
| `feat:` | `v1.3.0` |
| `!` no cabeçalho ou `BREAKING CHANGE:` no corpo | `v2.0.0` |
| Apenas `docs:`, `chore:`, `ci:` ou mensagens sem aumento de versão | Sem nova Release |

O maior incremento entre os commits do intervalo prevalece. A primeira publicação elegível usa `v0.1.0`. Por exemplo, `fix(packaging): corrige instalador` é elegível, e `ci: ajusta runner` sozinho desde a última tag mantém a versão. [Conventional Commits](https://www.conventionalcommits.org/pt-br/v1.0.0/)

Pushes com alterações apenas em Markdown, `docs/`, `LICENSE` ou `.gitignore` são ignorados. Para ignorar um push, inclua `[skip release]` na mensagem do último commit enviado. Commits com esse marcador também ficam fora do cálculo de aumento nas execuções seguintes. Quando houver uma publicação, as notas agrupam os commits em **Recursos**, **Correções** e **Outras alterações**. Vários commits em um push geram um build do último commit. A fila do Actions serializa as execuções por ref e deixa os builds em andamento terminarem. [Gatilhos e concorrência do GitHub Actions](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax)

## Arquivos gerados

| Arquivo | Build |
| --- | --- |
| `TouEmu-X.Y.Z-linux-amd64.deb` | Maven e jpackage no Ubuntu |
| `TouEmu-X.Y.Z-windows-x64.exe` | Maven, jpackage e WiX 3 no Windows |
| `TouEmu-X.Y.Z-android-universal.apk` | Gradle, R8 e assinatura Android |
| `TouEmu-X.Y.Z-android-arm64-v8a.apk`, `TouEmu-X.Y.Z-android-armeabi-v7a.apk` e `TouEmu-X.Y.Z-android-x86_64.apk` | APKs assinados por arquitetura |
| `SHA256SUMS.txt` | SHA-256 dos seis arquivos |

O Maven recebe `-Dtouemu.appVersion=X.Y.Z`. O Gradle recebe `-PtouemuVersion=X.Y.Z` e calcula o `versionCode` pela versão numérica. Os builds locais mantêm os valores padrão do POM. O workflow usa cache para Maven e Gradle.

Antes de enviar os artefatos, os jobs Linux e Windows verificam se o JAR usado pelo jpackage contém as classes do DS e do N64. O job Android executa `:app:testDebugUnitTest` junto com `:app:assembleRelease` para testar a integração dos dois consoles. Todos os APKs de distribuição continuam assinados em modo release.

Pull requests e execuções manuais com **dry_run** ligado deixam os arquivos somente em **Actions → Artifacts**. Para executar, abra **Actions → Instaladores do TouEmu → Run workflow**. Desmarcar **dry_run** em `main` permite a publicação, caso existam commits elegíveis.

## Configurar o repositório

1. Em **Settings → Actions → General**, habilite o GitHub Actions e permita as ações usadas no workflow. Em **Workflow permissions**, selecione **Read and write permissions** se a política da organização permitir. Confirme também que o job de Release pode solicitar `contents: write`. [Configurações de Actions](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-github-actions-settings-for-a-repository)
2. Se ainda precisar de uma chave, crie a keystore fora do Git com `keytool -genkeypair -storetype JKS -keystore touemu-release.jks -alias touemu -keyalg RSA -keysize 3072 -validity 10000`, a partir de uma pasta externa ao projeto. Preserve uma cópia segura para futuras atualizações. [Assinatura Android](https://developer.android.com/studio/publish/app-signing)
3. O job Android referencia o ambiente `TouEmu`. Os quatro Secrets abaixo podem ficar em **Settings → Environments → TouEmu → Environment secrets** ou em **Settings → Secrets and variables → Actions → Repository secrets**. Se houver o mesmo nome nos dois locais, o Secret do ambiente tem precedência. [Secrets no GitHub Actions](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)

| Secret | Valor |
| --- | --- |
| `KEYSTORE_BASE64` | Arquivo da keystore codificado em Base64 |
| `KEYSTORE_PASSWORD` | Senha da keystore |
| `KEY_ALIAS` | Alias da chave |
| `KEY_PASSWORD` | Senha da chave |

Para codificar a keystore em Linux, use `base64 -w0 caminho/da/chave.jks` em um terminal privado e copie o resultado diretamente para o campo do Secret no GitHub. No PowerShell, use `[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path 'caminho/da/chave.jks').Path))`. Mantenha o binário da keystore e o Base64 fora do Git.

O job Android exige os quatro Secrets em todas as execuções e lista os nomes ausentes no erro. Pull requests de forks e do Dependabot normalmente recebem os Secrets vazios. Nesses casos, o job Android falha e os jobs de desktop continuam produzindo seus artefatos. [Disponibilidade de Secrets no GitHub Actions](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)

## Conferir o primeiro push

1. Em **Actions**, abra a execução e confira a versão decidida em **Calcular versão**, os builds de Linux, Windows e Android e o job **Conferir instaladores e gerar SHA256SUMS**.
2. Confira **Publicar a Release do TouEmu**. O job reúne os seis instaladores, confere o SHA-256, carrega os arquivos em um rascunho e então publica. Uma reexecução pode concluir um rascunho interrompido.
3. Em **Releases**, confira a tag automática, o selo **Latest**, as notas e os sete arquivos em **Assets**. Para Android, baixe o APK universal ou somente o APK da sua arquitetura.

Se algum job falhar, confira:

- **Settings → Actions → General → Workflow permissions** em **Read and write** e permissão da organização para `contents: write`.
- Os quatro Secrets de assinatura no ambiente `TouEmu` ou no repositório, as regras de acesso ao ambiente e a correspondência entre keystore, alias e senhas.
- **Settings → Rules → Rulesets** e regras sobre criação de tags `v*` pelo token do workflow.
- Disponibilidade dos runners e o passo **Configurar WiX Toolset 3** no Windows. O `jpackage` do JDK 21 precisa de `candle.exe` e `light.exe`.

O GitHub também gera arquivos **Source code** a partir da tag. O `.gitattributes` exclui `BIOS/`, `target/` e os formatos locais de ROM e save da exportação. [Arquivos de código-fonte no GitHub](https://docs.github.com/en/repositories/working-with-files/using-files/downloading-source-code-archives)

[Instaladores locais](INSTALADORES.md) · [Android](ANDROID.md)
