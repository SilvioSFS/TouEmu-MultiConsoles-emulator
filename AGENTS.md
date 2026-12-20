# Diretrizes para agentes no TouEmu

Antes de alterar o projeto, leia [README.md](README.md) e os documentos em `docs/`:
[ARQUITETURA.md](docs/ARQUITETURA.md), [ENTRADA.md](docs/ENTRADA.md),
[ESTADO-DO-PROJETO.md](docs/ESTADO-DO-PROJETO.md), [CHANGELOG.md](docs/CHANGELOG.md) e
[FONTES-E-INSPIRACOES.md](docs/FONTES-E-INSPIRACOES.md).

Altere somente o necessário para a tarefa solicitada, sem quebrar a lógica de emulação já
funcional nem o restante da interface.

## Regra permanente para novos consoles e grandes otimizações

Esta regra vale para **toda nova integração de console** e para **toda grande otimização** no
TouEmu:

1. **Estudo prévio de documentação e referências.** Antes de implementar um console novo (ou
   reestruturar um núcleo para desempenho), estude a documentação técnica pública e como emuladores
   consolidados resolveram o problema. Exemplos de referência:
   - **GBA e DS:** GBATEK; mGBA, NanoBoyAdvance, melonDS, DeSmuME.
   - **GB/GBC:** Pan Docs; SameBoy, Gambatte.
   - **NES:** NESdev wiki; Mesen, Nestopia.
   - **N64:** n64brew wiki; Mupen64Plus, ares, ParaLLEl.
   - **PS1:** psx-spx; DuckStation.
   - **SNES:** bsnes, Snes9x.
   - **PS2:** PCSX2.
   - **Outros consoles:** escolha a documentação técnica pública e os emuladores mais respeitados e
     registre-os antes de começar.
2. **Registro obrigatório em [docs/FONTES-E-INSPIRACOES.md](docs/FONTES-E-INSPIRACOES.md).**
   Documente por console:
   - documentação técnica consultada;
   - emuladores usados como inspiração;
   - técnicas adotadas (arquitetura, escalonador, estratégia de renderização, tratamento de saves e
     BIOS, e compromissos entre precisão e desempenho).
3. **Implementação limpa (regra de licença).** Use apenas ideias, técnicas e especificações
   públicas. **Não copie nem traduza código** de projetos de terceiros (muitos têm licenças como
   GPL). Escreva tudo do zero, compatível com a licença MIT do TouEmu.
4. **Validação honesta com ROMs de teste públicas.** Valide o trabalho com ROMs de teste públicas e
   registre os resultados em [docs/ESTADO-DO-PROJETO.md](docs/ESTADO-DO-PROJETO.md). Nunca declare
   pronto o que não foi verificado; o que não puder ser testado em hardware real, ambiente gráfico
   ou Android deve ficar marcado explicitamente como **não verificado**.
5. **Paridade arquitetural e funcional.** Todo novo console deve seguir a mesma arquitetura
   (`core`, módulo próprio no Maven, integração em `ui` e compartilhamento de fontes em `android/`)
   e oferecer as mesmas funcionalidades dos consoles existentes:
   - áudio;
   - avanço rápido e rewind;
   - save states (além de saves de bateria);
   - cheats;
   - controles configuráveis;
   - multiplayer (quando aplicável ao console);
   - tema por console;
   - biblioteca e leitura de `.zip`;
   - instaladores desktop e aplicativo Android.

   Recursos que ficarem parcialmente implementados ou pendentes em um marco intermediário devem ser
   registrados de forma explícita em [docs/ESTADO-DO-PROJETO.md](docs/ESTADO-DO-PROJETO.md).

## Regras gerais do repositório

- **Sem ROMs, BIOS ou saves no Git:** nunca adicione arquivos de ROM, BIOS, firmware proprietário
  ou saves de usuário ao repositório.
- **Módulos e build:** o desktop usa Java 17+ / Maven (`core`, `gba`, `gbc`, `nes`, `nds`, `n64`,
  `ui`) e o aplicativo móvel usa Gradle em `android/` compartilhando os fontes Java de `core` e dos
  consoles.
- **Testes e marcos:** ao final de cada marco, compile o projeto, execute os testes unitários
  relevantes, atualize [docs/ESTADO-DO-PROJETO.md](docs/ESTADO-DO-PROJETO.md) e
  [docs/CHANGELOG.md](docs/CHANGELOG.md), explique ao usuário como testar e informe a mensagem de
  commit em português no padrão **Conventional Commits** (`feat:`, `fix:`, `perf:`, `docs:`,
  `refactor:`, `test:`, `chore:`).
