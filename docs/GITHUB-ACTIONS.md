# GitHub Actions e Releases

Para lançar uma versão, faça **Commit to main** e **Push origin** no GitHub Desktop. O Actions calcula a versão a partir da série **`1.0.0+`** combinando o **tamanho real das alterações de código** com as mensagens de commit desde a maior tag estável `vX.Y.Z`, valida a suíte de testes de versionamento, compila os instaladores de Linux, Windows e Android e publica a nova Release marcada como **Latest**. A tag é criada automaticamente no commit compilado. [Workflow](../.github/workflows/release.yml) · [Script](../.github/scripts/prepare-release.py) · [GitHub Desktop](https://docs.github.com/en/desktop/making-changes-in-a-branch/committing-and-reviewing-changes-to-your-project-in-github-desktop)

## Série `1.0.0` em diante

- Qualquer tag anterior abaixo de `v1.0.0` (como `v0.10.0`) ou um repositório sem tag gradua diretamente para **`v1.0.0`** na primeira publicação elegível.
- A partir de **`v1.0.0`**, todos os incrementos seguem Semantic Versioning (`X.Y.Z`):
  - **Patch** (`1.0.0 → 1.0.1`)
  - **Minor** (`1.0.1 → 1.1.0`)
  - **Major** (`1.1.0 → 2.0.0`)
- O POM raiz ([pom.xml](../pom.xml)), todos os submódulos Maven e o fallback do Android ([android/app/build.gradle](../android/app/build.gradle), [AndroidNetplay.java](../android/app/src/main/java/org/emu/android/AndroidNetplay.java)) acompanham a base **`1.0.0`**. No Android, `versionCode = major * 1_000_000 + minor * 1_000 + patch + 1` (`1.0.0` gera `1000001`, superior ao `10001` da `0.10.0`, permitindo atualização direta).

## Como o tamanho das alterações e os commits do GitHub Desktop definem a versão

O script [.github/scripts/prepare-release.py](../.github/scripts/prepare-release.py) analisa o diff líquido desde a última tag (`git diff --numstat -z -M <tag>..HEAD`, ignorando `*.md`, `docs/**`, `LICENSE`, `.gitignore` e `.gitattributes`) junto com as mensagens comentadas no GitHub Desktop:

### 1. Incremento automático pelo tamanho das alterações de código

| Tamanho das alterações desde a última tag | Incremento | Exemplo a partir de `v1.2.3` |
| --- | --- | --- |
| `0` arquivos de código (somente `*.md`, `docs/`, `LICENSE`, `.gitignore`, `.gitattributes`) | Nenhum | Sem nova Release |
| `≥ 1` arquivo de código/recurso abaixo dos limiares de *minor* (ex.: correção pontual ou ajuste pequeno) | **Patch** | `v1.2.4` |
| `≥ 250` linhas alteradas (`+` e `-`), **ou** (`≥ 10` arquivos e `≥ 100` linhas), **ou** (`≥ 3` módulos e `≥ 150` linhas) | **Minor** | `v1.3.0` |
| `≥ 4.000` linhas alteradas **e** `≥ 25` arquivos **e** `≥ 4` módulos (`core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `3ds`, `gamecube`, `ui`, `android`) | **Major** | `v2.0.0` |

### 2. Interação com as mensagens de commit no GitHub Desktop

| Mensagem comentada no GitHub Desktop | Efeito no cálculo |
| --- | --- |
| **Texto livre em português** (sem prefixo, ex.: *"Corrige áudio no GameCube"* ou *"Adiciona suporte Bluetooth"*) | Usa automaticamente o incremento pelo **tamanho das alterações** acima (**patch**, **minor** ou **major**). |
| `fix:`, `perf:`, `refactor:` (ou `[patch]`) | Garante no mínimo **patch** (sobe para **minor** ou **major** se o tamanho das alterações for maior). |
| `feat:` (ou `[minor]`) | Garante no mínimo **minor** (sobe para **major** se o tamanho for *major*). |
| `!:` no cabeçalho, `BREAKING CHANGE:` no corpo ou `[major]` | Garante **major** (`X+1.0.0`). |
| Apenas `docs:`, `chore:`, `ci:`, `style:` ou `test:` em todos os commits do intervalo | **Sem nova Release** (respeita intenção explícita de manutenção). |
| `[skip release]` na mensagem do último commit (ou em todos do intervalo) | **Sem nova Release**. |

- Os prefixos Conventional Commits aceitam inicial maiúscula ou minúscula (`Feat:` ou `feat:`), evitando surpresas ao digitar no GitHub Desktop. [Conventional Commits](https://www.conventionalcommits.org/pt-br/v1.0.0/)
- Prevalece sempre o maior incremento entre **tamanho das alterações** e **mensagem de commit** (`max(tamanho, commits)`), exceto quando bloqueado por `[skip release]` ou por commits exclusivamente de manutenção (`docs:`/`chore:`/`ci:`/`style:`/`test:`).
- Pushes com alterações apenas em Markdown, `docs/`, `LICENSE` ou `.gitignore` continuam sendo ignorados já no gatilho do workflow.
- Quando houver uma publicação, as notas da Release incluem a seção **Resumo do versionamento** (intervalo analisado, quantidade de arquivos, `+linhas / -linhas`, módulos tocados e motivo do incremento) e agrupam os commits em **Recursos**, **Correções**, **Melhorias** e **Outras alterações**.
- O job **Calcular versão** executa automaticamente os testes unitários do script ([test_prepare_release.py](../.github/scripts/test_prepare_release.py)) antes de calcular a versão.

## Arquivos gerados

| Arquivo | Build |
| --- | --- |
| `TouEmu-X.Y.Z-linux-amd64.deb` | Maven e jpackage no Ubuntu |
| `TouEmu-X.Y.Z-windows-x64.exe` | Maven, jpackage e WiX 3 no Windows |
| `TouEmu-X.Y.Z-android-universal.apk` | Gradle, R8 e assinatura Android |
| `TouEmu-X.Y.Z-android-arm64-v8a.apk`, `TouEmu-X.Y.Z-android-armeabi-v7a.apk` e `TouEmu-X.Y.Z-android-x86_64.apk` | APKs assinados por arquitetura |
| `SHA256SUMS.txt` | SHA-256 dos seis arquivos |

O Maven recebe `-Dtouemu.appVersion=X.Y.Z`. O Gradle recebe `-PtouemuVersion=X.Y.Z` e calcula o `versionCode` pela versão numérica. Os builds locais mantêm os valores padrão do POM (`1.0.0`). O workflow usa cache para Maven e Gradle.

Antes de enviar os artefatos, os jobs Linux e Windows verificam no JAR as classes dos consoles (DS, N64, 3DS, GameCube), Vulkan, `SmokeTestRunner`, todas as licenças de terceiros (`12/12`), as bibliotecas nativas apenas da plataforma-alvo e ausência de arquivos de BIOS/chaves/SDK Vulkan, além de rodar o teste de fumaça (`--smoke-test`) no instalador `.deb` e `.exe` (executando quadros reais de GBA, GBC e NES + `touemu_vk` + LWJGL `core`/`shaderc`/`VMA` + `PlatformNatives: OK`). O job Android executa `:app:testDebugUnitTest` junto com `:app:assembleRelease` e valida a assinatura (`apksigner`), manifesto (`aapt2 dump badging`), isolamento estrito por ABI em cada APK dividido, símbolos JNI exportados nas `.so` via NDK (`llvm-nm -D`), preservação pelo R8 (`dexdump`) e licenças (`assets/licenses/`).

Pull requests e execuções manuais com **dry_run** ligado deixam os arquivos somente em **Actions → Artifacts**. Para executar, abra **Actions → Instaladores do TouEmu → Run workflow**. Desmarcar **dry_run** em `main` permite a publicação, caso existam alterações elegíveis.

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

## Conferir o push para `v1.0.0` e próximas versões

1. Em **Actions**, abra a execução e confira o passo **Testar cálculo de versão** e a versão decidida em **Calcular versão** (na primeira publicação após `v0.10.0`, aparecerá `Build: 1.0.0`), os builds de Linux, Windows e Android e o job **Conferir instaladores e gerar SHA256SUMS**.
2. Confira **Publicar a Release do TouEmu**. O job reúne os seis instaladores, confere o SHA-256, carrega os arquivos em um rascunho e então publica. Uma reexecução pode concluir um rascunho interrompido.
3. Em **Releases**, confira a tag automática (`v1.0.0`, `v1.0.1`, `v1.1.0`, …), o selo **Latest**, a seção **Resumo do versionamento** nas notas e os sete arquivos em **Assets**. Para Android, baixe o APK universal ou somente o APK da sua arquitetura.

Se algum job falhar, confira:

- **Settings → Actions → General → Workflow permissions** em **Read and write** e permissão da organização para `contents: write`.
- Os quatro Secrets de assinatura no ambiente `TouEmu` ou no repositório, as regras de acesso ao ambiente e a correspondência entre keystore, alias e senhas.
- **Settings → Rules → Rulesets** e regras sobre criação de tags `v*` pelo token do workflow.
- Disponibilidade dos runners e o passo **Configurar WiX Toolset 3** no Windows. O `jpackage` do JDK 21 precisa de `candle.exe` e `light.exe`.

O GitHub também gera arquivos **Source code** a partir da tag. O `.gitattributes` exclui `BIOS/`, `target/` e os formatos locais de ROM e save da exportação. [Arquivos de código-fonte no GitHub](https://docs.github.com/en/repositories/working-with-files/using-files/downloading-source-code-archives)

[Instaladores locais](INSTALADORES.md) · [Android](ANDROID.md)
