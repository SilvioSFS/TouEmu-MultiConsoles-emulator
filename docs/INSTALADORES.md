# Instaladores Linux e Windows

Gere cada pacote no sistema de destino, na pasta que contém o [POM principal](../pom.xml). A versão atual do POM é `0.1.0`. O Maven precisa rodar com um JDK completo que inclua `jpackage` e `jlink`. O JDK 21 é a referência do workflow. Use também Maven, CMake 3.24 ou superior e um compilador C/C++ para as bibliotecas nativas do mGBA e binjnes.

## Como o Maven chama o jpackage

1. Em `package`, o Assembly Plugin cria `ui/target/ui-<versão>-jar-with-dependencies.jar`.
2. Com `-Pinstaller`, o Resources Plugin copia esse JAR para `ui/target/jpackage-input/` em `pre-integration-test`.
3. Em `verify`, o Exec Maven Plugin chama `jpackage` pelo JDK do Maven. Os perfis `jpackage-linux` e `jpackage-windows` são ativados pelo sistema operacional e selecionam o arquivo de argumentos e o ícone.
4. Os argumentos comuns definem o nome `TouEmu`, a versão do POM, a classe `org.example.touemu.ui.Main`, a licença MIT e os módulos `java.desktop` e `jdk.unsupported` para o runtime embutido. Os pacotes são escritos em `ui/target/installers/`.

| Plataforma | Configuração da plataforma | Saída |
| --- | --- | --- |
| Linux | [linux.args](../ui/src/main/packaging/linux.args) usa `--type deb`, nome `touemu`, revisão `1`, entrada no menu e ícone PNG | `ui/target/installers/touemu_0.1.0-1_amd64.deb` no Linux x64 |
| Windows | [windows.args](../ui/src/main/packaging/windows.args) usa `--type exe`, opção de diretório, grupo TouEmu no menu Iniciar, seleção de atalhos e UUID de atualização. Usa o ícone ICO | `ui/target/installers/*.exe` |

[Perfis do POM de UI](../ui/pom.xml) · [Manual do jpackage para JDK 21](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jpackage.html).

## Linux Mint ou Ubuntu

Instale o CMake e o compilador, o Maven e um JDK completo. Para o `.deb`, instale também `fakeroot` e `dpkg-dev`.

```bash
sudo apt install openjdk-21-jdk maven cmake build-essential fakeroot dpkg-dev
mvn -v
cmake --version
mvn -Pinstaller clean verify
dpkg-deb -I ui/target/installers/touemu_0.1.0-1_amd64.deb
```

Na máquina de destino, use o nome do pacote baixado. Abra **TouEmu** no menu de aplicativos após instalar.

```bash
sudo apt install ./touemu_0.1.0-1_amd64.deb
```

## Windows

Instale o JDK 21, Maven, CMake e o Visual Studio Build Tools com desenvolvimento para desktop em C++. Para reproduzir o workflow, instale o **WiX Toolset 3** e disponibilize `candle.exe` e `light.exe` no `PATH`. Use um terminal PowerShell com acesso a essas ferramentas.

```powershell
mvn -v
cmake --version
Get-Command candle.exe, light.exe
mvn -Pinstaller clean verify
Get-ChildItem ui/target/installers/*.exe
```

Abra o executável produzido. O assistente está configurado para oferecer as opções de pasta, menu Iniciar e atalho na área de trabalho. A geração e a instalação do `.exe` ainda precisam de verificação em Windows.

## Build com código-fonte local

Use `-Dmgba.archive=/caminho/mgba-0.10.5.tar.gz` para o mGBA e `-Dbinjnes.source=/caminho/binjnes` para o diretório extraído da revisão fixada do binjnes. O CMake verifica o SHA-256 também com fontes locais. `mvn -o` usa o cache de plugins e dependências Java. Para compilar sem rede, indique os dois caminhos e tenha os plugins e dependências Java no cache. [Revisão fixada do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

A confirmação do pacote Linux e o que falta testar estão em [Estado do projeto](ESTADO-DO-PROJETO.md). O fluxo de referência para publicar os instaladores está em [GitHub Actions](GITHUB-ACTIONS.md).
