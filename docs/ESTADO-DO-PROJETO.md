# Estado do projeto

Levantamento de 9 de dezembro de 2026. A tabela descreve a árvore de trabalho atual. A coluna de evidência distingue os testes locais da leitura de código. Compatibilidade com outros títulos e sistemas depende de testes adicionais.

| Recurso | GBA | GB/GBC | NES | Evidência |
| --- | --- | --- | --- | --- |
| Abrir e validar ROM solta | Funcionando | Funcionando | Funcionando | FireRed no GBA e cartuchos sintéticos para GBC e NES em testes Linux. `RomLoader` verifica extensão e cabeçalho |
| Abrir ROM em ZIP | Funcionando | Funcionando | Funcionando | FireRed em ZIP verificado no Linux. Para GB/GBC e NES, verificado pelo fluxo comum de `RomLoader` e da janela |
| Lista de escolha para ZIP com várias ROMs | Funcionando | Funcionando | Funcionando | Fluxo comum confirmado por leitura de `EmulatorWindow` e `RomLoader` |
| Configurar e executar a BIOS ou boot ROM | Funcionando | Funcionando | Não se aplica | Reset em `0x00000000` verificado para GBA e GBC. O NES usa `BootRom.notRequired()` |
| Inicializar a CPU pelo cartucho sem BIOS | Funcionando | Funcionando | Não implementado | Reset direto observado em `0x08000000` no FireRed e `0x0100` no GBC sintético. No NES, abre o arquivo, com CPU ainda pendente |
| Executar quadros e desenhar o jogo | Funcionando | Funcionando | Não implementado | Quadros do FireRed e imagem de teste do GBC verificados. NES usa `BlankVideo` e taxa zero |
| Tela retrô, moldura, escala, filtros e scanlines | Funcionando | Funcionando | Funcionando | Validados na janela. No NES, os efeitos atuam sobre a imagem provisória |
| Rodapé com console, nome da ROM, BIOS e FPS | Funcionando | Funcionando | Parcial | A interface mostra console, nome e estado de boot. No NES, sem execução, o indicador fica em `— FPS` |
| Teclado configurável e integração com o jogo | Funcionando | Funcionando | Parcial | `InputBindings` e `InputController` ligam a entrada ao mGBA. O NES recebe o estado de entrada, sem núcleo para consumi-lo |
| Gamepad físico, conexão e remapeamento | Não verificado | Não verificado | Não verificado | Implementação GLFW e diálogo presentes. Teste com dispositivos físicos pendente |
| Saída de áudio | Não implementado | Não implementado | Não implementado | O código do mGBA limpa os buffers nativos. Falta encaminhar o áudio a uma saída |
| Cálculo de caminho de `.sav` e de estado | Funcionando | Funcionando | Funcionando | Funções de `SaveStorage` usam o nome do cartucho, inclusive de entradas ZIP |
| Leitura e gravação persistentes de `.sav` e save states | Não implementado | Não implementado | Não implementado | Nenhuma sessão ou menu chama uma implementação de `SaveStorage` |
| Histórico de jogos recentes | Não implementado | Não implementado | Não implementado | `RomImage` mantém a origem durante a sessão. Não há histórico persistente ou menu de recentes |

## Build executado

**Compilação concluída com código de saída 0** nos módulos `core`, `gba`, `gbc`, `nes` e `ui`. A verificação rodou em cópia temporária do projeto, no Linux Mint x86-64, com Maven 3.8.7, CMake 3.28.3 e JDK local 27.0.1.0.3. O POM compilou as classes para Java 17. O arquivo oficial do mGBA 0.10.5 já estava disponível localmente e seu SHA-256 foi verificado pelo CMake.

```bash
mvn -q -o -Dmgba.archive=/caminho/mgba-0.10.5.tar.gz compile
mvn -q -o -Dmgba.archive=/caminho/mgba-0.10.5.tar.gz -Pinstaller verify
```

| Recurso compartilhado | Estado | Evidência |
| --- | --- | --- |
| Build Maven e biblioteca nativa no Linux x86-64 | Funcionando | `compile` gerou as classes e `libtouemu_mgba.so` |
| Pacote `.deb` | Funcionando | `verify` gerou `touemu_0.1.0-1_amd64.deb`. `dpkg-deb` confirmou pacote `touemu`, versão `0.1.0-1` e arquitetura `amd64`. O lançador do pacote extraído respondeu a `--help` |
| Pacote `.exe`, assistente e atalhos | Não verificado | Perfil Maven e argumentos do `jpackage` presentes. Resta compilar e instalar no Windows |
| Publicação automática pelo GitHub | Não implementado na raiz Git consultada | O workflow de referência está na pasta pai. Disponibilidade de Releases e políticas do remoto não verificadas |
| Exclusão de arquivos locais e de build no Git | Parcial | O `.gitignore` está na pasta pai. O índice da raiz Maven rastreia quatro arquivos de BIOS e 57 entradas em `target/` |

A validação de execução foi limitada ao FireRed e a um cartucho sintético de GBC. Os testes locais observaram quadros em GBA/GBC com firmware e em inicialização direta. O teste de NES confirmou carregamento e interface. O build não comprova compatibilidade ampla de jogos.

## Inconsistências e pontos a confirmar

- **Histórico e layout Git.** A mensagem de `737ceb9` menciona correção da tela preta, `.gitignore` e workflow. Na revisão há `BlankVideo` nos três consoles e os dois arquivos de configuração estão fora da árvore Git do projeto.
- **Arquivos rastreados.** O índice contém `BIOS/gba_bios.bin`, `BIOS/gba_bios.zip`, `BIOS/GBC Bios (gbc_bios.bin).zip` e `BIOS/SNES Bios.zip`. O Maven prepara os pacotes com o JAR da aplicação. A ausência desses arquivos no instalador é independente da presença deles no Git.

### Perguntas a confirmar

- **Qual raiz deve ser usada para publicar o projeto?** A raiz do Maven e a pasta pai com o workflow estão separadas e há um repositório extra em `TouEmu/`.
- **O GitHub remoto tem Actions habilitado, permissões de release e tags publicadas?** A validação local não consultou as configurações da conta ou do repositório remoto.
- **O build com Temurin 21 e a instalação do `.exe` passam em Windows?** Falta executar o fluxo do WiX e verificar os atalhos e o núcleo nativo no sistema de destino.
- **Quais dispositivos e títulos são compatíveis?** Falta testar gamepads físicos, outros títulos de GB/GBC e GBA e as arquiteturas além do Linux x86-64.
