# Fazendo a Sua Própria Versão (Fork) do TouEmu

O código próprio do **TouEmu** é aberto sob a **[Licença MIT](../LICENSE)** (`Copyright (c) 2026 SilvioSFS`). Este guia explica passo a passo como criar, personalizar, compilar e publicar a **sua própria versão (fork)** do emulador para **Linux**, **Windows** e **Android**, cumprindo todas as obrigações de marca e licença.

---

## 1. Faça o fork e clone o repositório

1. No GitHub, abra o repositório oficial e clique em **Fork** para criar uma cópia na sua conta.
2. Clone o seu fork localmente:

```bash
git clone https://github.com/SEU-USUARIO/SEU-REPOSITORIO.git
cd SEU-REPOSITORIO
```

3. Antes de alterar qualquer identidade visual, leia [docs/MARCA.md](MARCA.md): você tem liberdade total sobre o código (inclusive uso comercial), mas versões modificadas devem usar **outro nome, outro ícone/logotipo, outro slogan e outro `applicationId` Android**.

---

## 2. Renomeie com segurança usando `tools/rebrand`

O script executável [tools/rebrand](../tools/rebrand) automatiza a troca de nome, slogan, fabricante, pacote Java/Maven (`org.emu`), símbolos JNI em C (`Java_org_emu_*`), `applicationId`/`namespace` Android, metadados do `jpackage` (incluindo um novo `--win-upgrade-uuid` determinístico para o instalador Windows), checagens do GitHub Actions e ícones PNG/ICO — **preservando intactos `LICENSE` e `THIRD-PARTY-NOTICES.md`**.

### 2.1 Simule primeiro (`--dry-run`, modo padrão)

Nenhum arquivo é alterado no modo simulação:

```bash
./tools/rebrand \
  --name "MeuEmu" \
  --package "com.seunome.meuemu" \
  --slogan "MeuEmu, meu emulador retrô" \
  --slug "meuemu" \
  --vendor "Seu Nome" \
  --icon-png /caminho/meu-icone-256.png \
  --icon-ico /caminho/meu-icone.ico \
  --logo-png /caminho/meu-logo.png \
  --dry-run
```

### 2.2 Aplique após conferir o plano (`--apply`)

```bash
./tools/rebrand \
  --name "MeuEmu" \
  --package "com.seunome.meuemu" \
  --slogan "MeuEmu, meu emulador retrô" \
  --slug "meuemu" \
  --vendor "Seu Nome" \
  --icon-png /caminho/meu-icone-256.png \
  --icon-ico /caminho/meu-icone.ico \
  --logo-png /caminho/meu-logo.png \
  --apply
```

Em seguida, valide a compilação e os testes:

```bash
mvn -Pinstaller verify
python3 tools/spdx-header.py --check
python3 tools/check-licenses.py --maven --gradle --native
```

---

## 3. Troque temas, cores, logotipo e ícones

1. **Ícones e logotipo principais:** caso não tenha passado `--icon-png`/`--icon-ico`/`--logo-png` ao `tools/rebrand`, substitua manualmente:
   - `ui/src/main/resources/<seu/pacote>/ui/art/touemu-icon.png` (`256×256` RGBA, desktop e `.deb`);
   - `ui/src/main/resources/<seu/pacote>/ui/art/touemu-icon.ico` (multi-resolução `16..256`, Windows `.exe`);
   - `ui/src/main/resources/<seu/pacote>/ui/art/touemu-logo.png` (logotipo da tela inicial desktop);
   - `android/app/src/main/res/drawable-nodpi/touemu.png` (ícone Android; cor de fundo em `android/app/src/main/res/values/colors.xml`).
2. **Temas em JSON:** edite os arquivos em `ui/src/main/resources/<seu/pacote>/ui/themes/` (`high-contrast.json`, `nds.json`, `n64.json`, `gamecube.json`, `n3ds.json`) ou exporte um tema personalizado pelo menu **Preferências → Temas por console…**.
   - **Atenção:** `n64.json` e `nds.json` embutem campos `logoPng` e `iconPng` em Base64 com o wordmark `"TouEmu"`. Remova esses campos (para usar seu logotipo padrão) ou troque pelos seus próprios PNGs em Base64.
3. **Paletas programáticas:** os temas padrão dos consoles e do Android ficam em `RetroTheme.java` (desktop) e `AndroidTheme.java` (Android). Consulte [docs/TEMAS.md](TEMAS.md) para o formato completo.

---

## 4. Configure os secrets de assinatura Android e use a Release automática

O workflow [.github/workflows/release.yml](../.github/workflows/release.yml) gera automaticamente instaladores **Linux `.deb`**, **Windows `.exe`**, **4 APKs Android assinados** (`universal`, `arm64-v8a`, `armeabi-v7a`, `x86_64`), `SHA256SUMS.txt`, `LICENSE` e `THIRD-PARTY-NOTICES.md`.

### 4.1 Gerar sua chave de assinatura Android (Keystore)

```bash
keytool -genkeypair -v \
  -keystore meuemu-release.jks \
  -keyalg RSA -keysize 4096 -validity 10000 \
  -alias meuemu
base64 -w 0 meuemu-release.jks > keystore.b64
```

*(Nunca envie `.jks` nem `.b64` para o Git!)*

### 4.2 Configurar no GitHub Actions

1. No seu fork no GitHub, abra **Settings → Environments** e crie o ambiente **`TouEmu`** (ou altere `environment:` no `.github/workflows/release.yml` para o nome do seu ambiente).
2. Em **Environment secrets**, cadastre os 4 segredos obrigatórios:
   - `KEYSTORE_BASE64`: conteúdo de `keystore.b64` (em linha única);
   - `KEYSTORE_PASSWORD`: senha do keystore;
   - `KEY_ALIAS`: alias da chave (ex.: `meuemu`);
   - `KEY_PASSWORD`: senha da chave.
3. Em **Settings → Actions → General → Workflow permissions**, confirme que o workflow tem permissão para criar Releases (`contents: write` já está declarado no YAML).

### 4.3 Testar e publicar

- **Teste sem publicar Release:** vá em **Actions → Instaladores → Run workflow** com `dry_run = true` (padrão). Os instaladores serão gerados, validados pelos smoke tests e disponibilizados como artefatos do workflow.
- **Publicar Release automática:** faça commit e push na branch `main` (ou rode manualmente com `dry_run = false`). Para pular uma publicação, inclua `[skip release]` na mensagem do último commit. Consulte [docs/GITHUB-ACTIONS.md](GITHUB-ACTIONS.md) para detalhes do cálculo automático de versão.

---

## 5. Como adicionar um novo console

Siga a arquitetura modular descrita em [docs/ARQUITETURA.md](ARQUITETURA.md) e as regras de licença em [AGENTS.md](../AGENTS.md) e [docs/FONTES-E-INSPIRACOES.md](FONTES-E-INSPIRACOES.md):

1. **Estudo limpo:** use apenas documentação técnica pública da plataforma e/ou código com licença compatível (nunca copie código `GPL`/`LGPL`/`AGPL`). Registre suas referências em `docs/FONTES-E-INSPIRACOES.md`.
2. **Crie um módulo Maven próprio** (ex.: `snes/`), compilando em **Java 17 puro** sem importar `org.lwjgl.*` nem `java.awt.*` (mantendo o compartilhamento direto com o Android).
3. **Implemente os contratos de `core/`:** `Console`, `Video`, `Audio`, `Input` e suporte opcional a `StateCodec` (save states e rewind).
4. **Registre o novo console** em:
   - `ConsoleType.java` e `RomLoader.java` (`core/`);
   - `pom.xml` (`<modules>`), `ui/pom.xml` (dependência do módulo) e `android/app/build.gradle` (`sourceSets.main.java.srcDirs`);
   - `EmulatorWindow.java`, `RetroTheme.java` e `AndroidTheme.java` / `GameSession.java` (paridade de áudio, save states, rewind, cheats, controles, tema, `.zip` e biblioteca).
5. **Adicione testes automatizados** (incluindo verificação com ROMs de teste públicas) e valide com `mvn verify`.

---

## 6. Compilação reproduzível dos núcleos nativos (Linux, Windows e Android) e relinkagem LGPL-2.1

Qualquer pessoa pode recompilar do zero e de forma reproduzível as três bibliotecas nativas (`libtouemu_mgba`, `libtouemu_nes` e `libtouemu_vk` / `.dll`), cumprindo integralmente a **MPL-2.0 §3.2** (mGBA) e a **LGPL-2.1 §6(a)** (relinkagem de `blip_buf`).

### 6.1 Origens fixadas por versão, commit e SHA-256

| Biblioteca gerada | Componente de origem | Versão / commit fixado | Licença | Integridade (SHA-256) |
| --- | --- | --- | --- | --- |
| `libtouemu_mgba.so` / `touemu_mgba.dll` | **mGBA** (+ `blip_buf` + `inih` embutidos) | Tag [`0.10.5`](https://github.com/mgba-emu/mgba/tree/0.10.5) (`https://codeload.github.com/mgba-emu/mgba/tar.gz/refs/tags/0.10.5`) | `MPL-2.0` (`blip_buf`: `LGPL-2.1`, `inih`: `BSD-3-Clause`) | `91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14` ([CMakeLists.txt](../core/src/main/native/CMakeLists.txt)) |
| `libtouemu_nes.so` / `touemu_nes.dll` | **binjnes** | Commit [`e2f5871a28ff189daa82b70be9324a42e2aaf9fd`](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd) | `MIT` | 10 arquivos verificados individualmente por SHA-256 em [binjnes.cmake](../core/src/main/native/binjnes.cmake) |
| `libtouemu_vk.so` / `touemu_vk.dll` | **touemu_vk** (código próprio) | [touemu_vk.c](../core/src/main/native/touemu_vk.c) | `MIT` | Código no próprio repositório (sem Vulkan SDK) |

### 6.2 Scripts de build reproduzível

- **Linux x86-64** (requer JDK 17+, `cmake >= 3.24`, `build-essential`):
  ```bash
  ./tools/build-natives-linux.sh
  # ou modo simulação:
  ./tools/build-natives-linux.sh --dry-run
  ```
- **Windows x64** (PowerShell com JDK 17+, CMake `>= 3.24` e Visual Studio Build Tools C++, CRT estático `/MT`):
  ```powershell
  .\tools\build-natives-windows.ps1
  # ou modo simulação:
  .\tools\build-natives-windows.ps1 -DryRun
  ```
- **Android (`arm64-v8a`, `armeabi-v7a`, `x86_64`)** (requer Android NDK `28.2.13676358` e CMake `>= 3.24`):
  ```bash
  ./tools/build-natives-android.sh --ndk "$ANDROID_HOME/ndk/28.2.13676358"
  # ou modo simulação:
  ./tools/build-natives-android.sh --dry-run
  ```

### 6.3 Como substituir e relinkar `blip_buf` (LGPL-2.1 §6(a))

1. Baixe o tarball oficial do mGBA `0.10.5`, extraia-o e substitua `src/third-party/blip_buf/blip_buf.c` (e `blip_buf.h`, se desejar) pela sua versão modificada.
2. Recompacte em `mgba-custom.tar.gz`.
3. Recompile `libtouemu_mgba` em qualquer plataforma passando `--mgba-archive` e `--allow-custom-mgba` (ou `-DMGBA_ARCHIVE=... -DMGBA_ARCHIVE_SHA256=...` no Maven/Gradle):

```bash
# Linux
./tools/build-natives-linux.sh --mgba-archive /caminho/mgba-custom.tar.gz --allow-custom-mgba

# Windows (PowerShell)
.\tools\build-natives-windows.ps1 -MgbaArchive C:\caminho\mgba-custom.tar.gz -AllowCustomMgba

# Android
./tools/build-natives-android.sh --ndk "$ANDROID_HOME/ndk/28.2.13676358" \
  --mgba-archive /caminho/mgba-custom.tar.gz --allow-custom-mgba
```

---

## 7. Mantenha os avisos de licença obrigatórios

Ao distribuir sua versão (gratuita ou comercial):

1. **Licença MIT do TouEmu:** mantenha o arquivo [LICENSE](../LICENSE) com o aviso original `Copyright (c) 2026 SilvioSFS` (você pode acrescentar sua própria linha `Copyright (c) 2027 Seu Nome` para as suas alterações).
2. **Avisos de terceiros:** preserve [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) (e a cópia idêntica em `android/app/src/main/assets/licenses/THIRD-PARTY-NOTICES.md`), todos os arquivos em `META-INF/licenses/` e `org/emu/ui/font/OFL.txt` (enquanto usar `Pixelify Sans`).
3. **Obrigações de `mGBA` (`MPL-2.0`) e `blip_buf` (`LGPL-2.1`):**
   - Se mantiver `libtouemu_mgba`, entregue os textos `mGBA.txt`, `blip_buf.txt` e `inih.txt` nos pacotes e mantenha acessível a origem do código-fonte do mGBA `0.10.5` (e de qualquer alteração feita em arquivos MPL-2.0).
   - **Atenção se o seu fork for de código fechado (proprietário):** a licença MIT permite fechar o código próprio do emulador, mas se você distribuir `libtouemu_mgba` em um produto fechado precisará continuar cumprindo a **LGPL-2.1 §6** para o `blip_buf` (fornecendo os arquivos-objeto `.o`/`.obj` para relinkagem ou trocando `libmgba` para biblioteca dinâmica `.so`/`.dll` substituível) e a **MPL-2.0** para o `mGBA`. Se remover os núcleos `mGBA` (GBA/GBC), o restante do código próprio + `binjnes` (`MIT`) + LWJGL (`BSD-3`/`MIT`/`zlib`/`Apache-2.0`) não possui nenhum componente LGPL ou MPL.
4. **Rode o verificador de licenças no CI:** mantenha `python3 tools/check-licenses.py` ativo no seu workflow para impedir dependências incompatíveis.

---

## 8. Onde colocar BIOS, chaves e firmwares (fora do Git)

**Nunca adicione ROMs, BIOS, chaves criptográficas (`aes_keys.txt`, `boot9.bin`, `IPL.bin`, etc.) nem binários do Vulkan SDK ao seu repositório ou aos instaladores.**

- No desktop, coloque seus arquivos pessoais em uma pasta externa `BIOS/` (ao lado do executável ou escolhida em **Arquivo → BIOS → Assistente de BIOS e chaves…**).
- No Android, selecione cada arquivo em **Menu → Arquivo → BIOS e Firmware**.
- O `.gitignore` e os smoke tests do CI já bloqueiam automaticamente qualquer vazamento acidental. Consulte [docs/BIOS.md](BIOS.md) para a lista completa de nomes e tamanhos esperados por console.
