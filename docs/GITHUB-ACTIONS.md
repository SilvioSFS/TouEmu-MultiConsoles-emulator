# GitHub Actions e Releases

O workflow `.github/workflows/release.yml` está **ausente da raiz Git que contém o POM e os módulos**. Há um arquivo de referência na pasta pai, em `../.github/workflows/release.yml`. O histórico até `737ceb9` e o índice local da raiz Maven não contêm o workflow. Uma tag desse repositório não dispara aquele arquivo da pasta pai. A configuração efetiva do GitHub remoto e a existência de Releases publicadas estão a confirmar.

## O que o arquivo da pasta pai faz

- Escuta `push` de tags que casem com `v*`. A tarefa `build` ainda exige `github.event.created`, ou seja, criação da referência. Um push comum para a branch ou a atualização de uma tag existente não equivale a criar uma tag.
- Faz checkout do conteúdo apontado pela tag. A matriz roda em `ubuntu-latest` para o `.deb` e em `windows-latest` para o `.exe`. Usa Temurin 21 com cache Maven. No Linux instala `fakeroot` e `dpkg-dev`. No Windows procura WiX 3 e, se necessário, baixa o pacote fixado com verificação SHA-256. O script exige `candle.exe` e `light.exe`.
- Executa `mvn -B -ntp -Pinstaller clean verify`. Cada runner exige exatamente um instalador não vazio em `ui/target/installers/` e envia seu artefato.
- O job `release` depende dos dois builds e recebe `contents: write`. Reúne os instaladores e usa `gh` com o token do workflow. Cria uma Release em rascunho se preciso, envia o `.deb` e o `.exe` e publica a Release. Se já estiver publicada, verifica se ela tem os dois arquivos esperados. Uma Release publicada incompleta gera falha.

O workflow presume que o `pom.xml` está na raiz do checkout. Ele também presume a disponibilidade de CMake e de compiladores C/C++ nos runners. O build atual usa essas ferramentas na etapa nativa e o arquivo de referência não as instala nem verifica explicitamente.

## Lista de verificação

- [ ] Rode `git rev-parse --show-toplevel`. Confirme que a raiz contém o `pom.xml` e o workflow em `.github/workflows/release.yml`. Confira o **commit apontado pela tag**, não só o arquivo existente no disco.
- [ ] Confira a regra `push.tags: ['v*']` e o requisito de criação da tag no job. Para uma primeira publicação, confira o nome `v0.1.0`, o commit apontado e o destino `origin`. O comando de envio de uma tag local já criada é `git push origin v0.1.0`.
- [ ] Em **Settings → Actions → General**, confirme que Actions está habilitado e que a política permite as ações usadas pelo workflow. Verifique também as restrições definidas pela organização. [Configurações do GitHub Actions](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-github-actions-settings-for-a-repository).
- [ ] Em **Settings → Actions → General → Workflow permissions**, confira as permissões do `GITHUB_TOKEN`. **Read and write permissions** é a opção padrão mais ampla. Para este workflow, o job de release pede apenas a escrita necessária em `contents` no YAML. Se a publicação falhar por autorização, confirme que as políticas do repositório e da organização permitem a escrita pedida pelo job. [Permissões do token no YAML](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#permissions).
- [ ] Na aba **Actions**, confirme que os runners `ubuntu-latest` e `windows-latest` iniciaram. Se o build falhar antes do empacotamento, verifique JDK, Maven, CMake, compilador C/C++ e acesso às dependências.
- [ ] Confira as ferramentas do pacote. No Linux, verifique `fakeroot` e `dpkg-dev`. No Windows, verifique se o WiX Toolset 3 e seus dois executáveis ficaram no `PATH`. Veja também [Instaladores](INSTALADORES.md).
- [ ] Se os builds passarem e a publicação falhar, confirme que cada build enviou seu instalador, que o job `release` recebeu os dois artefatos e que a Release existe com ambos os arquivos em **Assets**.

```bash
git rev-parse --show-toplevel
git ls-tree v0.1.0 -- pom.xml .github/workflows/release.yml
git ls-remote --tags origin refs/tags/v0.1.0
```
