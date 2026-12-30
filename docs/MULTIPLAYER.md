# Multiplayer local e online

## Matriz atual por console

| Console | Local (mesmo aparelho) | Online (TCP experimental) | Android |
| --- | --- | --- | --- |
| **NES** | 2 jogadores (teclado e/ou controles) | Sala TCP experimental (2 jogadores) | 2 jogadores locais (controles) + sala TCP experimental |
| **GB / GBC** | Cabo link simulado entre 2 instâncias (`.zip` suportado) | Sala TCP experimental (2 instâncias em link) | Cabo link local + sala TCP experimental |
| **GBA** | Cabo link simulado entre 2 instâncias (`.zip` suportado) | Sala TCP experimental (2 instâncias em link) | Cabo link local + sala TCP experimental |
| **Nintendo DS** | **Sem fio local simulado direto na janela principal** (2 instâncias lado a lado `512 × 384`, toque independente nas duas telas inferiores, `.zip` suportado) | Indisponível | 2 instâncias locais lado a lado (não verificado em APK real) |
| **Nintendo 64** | Até **4 portas** na mesma sessão (`Controller Pak` 32 KiB e `Rumble Pak`) | Sala TCP experimental (2 jogadores, botões + analógico) | Até 4 portas locais (não verificado em APK real) |
| **Nintendo GameCube** | Até **4 portas** na mesma sessão (analógico, C-stick e gatilhos) | Sala TCP experimental (2 jogadores, botões + analógico principal) | Até 4 portas locais + sala TCP experimental (não verificado em APK real) |
| **Nintendo 3DS** | Sessão individual (1 jogador) | Indisponível | Sessão individual (1 jogador) |

> **Registro honesto de verificação:** os testes automatizados no Linux verificaram localmente NES 2P, cabo link GBA/GBC, DS sem fio local (`DsWireless` + `LinkedNdsConsole` + toque duplo), N64 4 portas (`Controller Pak`/`Rumble Pak`), GameCube 4 portas e loopback TCP (`127.0.0.1`) de NES, GBA/GBC link, N64 e GameCube com cartuchos sintéticos. **Internet pública (WAN), Windows, Android (APK real), vibração física e partidas multiplayer completas em jogos comerciais permanecem não verificados.**

---

## Multiplayer local

### NES (2 jogadores)

1. Abra a ROM normalmente pelo menu **Arquivo**.
2. Use **Emulação → Multiplayer local → Atribuir controles…** para definir teclado e/ou gamepads distintos para **Jogador 1** e **Jogador 2**.

### GBA e GB/GBC (cabo link local entre 2 instâncias)

1. Abra o primeiro cartucho (inclusive dentro de `.zip`).
2. Use **Emulação → Multiplayer local → Abrir segundo cartucho…** e escolha o segundo cartucho do mesmo console.
3. As duas telas aparecem lado a lado (`LinkedConsole`), com áudio do primeiro cartucho. Use **Atribuir controles…** para configurar J1 e J2, e **Encerrar cabo link** para retornar ao cartucho principal.
4. Save states e rewind ficam temporariamente desativados durante a sessão em link.

### Nintendo DS (sem fio local simulado na janela principal)

1. Abra o primeiro cartucho do DS normalmente pelo menu **Arquivo** (pode estar em `.zip`; **não** é necessário ativar o Modo desenvolvedor).
2. Abra **Emulação → Multiplayer local → Conectar segundo DS…** e escolha o segundo cartucho `.nds` (ou `.zip`).
3. As duas instâncias (`LinkedNdsConsole`) abrem lado a lado na janela principal em grade **2 × 2** (`512 × 384`, com dobradiças):
   - **Esquerda:** DS 1 (Jogador 1 — controles J1, áudio, save em disco preservado automaticamente).
   - **Direita:** DS 2 (Jogador 2 — controles J2; save do segundo DS é descartado ao desconectar).
   - **Toque independente:** clique ou arraste na tela inferior esquerda para tocar no DS 1, ou na tela inferior direita para tocar no DS 2 (respeita **Tela → Telas do DS → Inverter telas**).
   - O rodapé mostra os dois cartuchos (`ROM 1 ↔ ROM 2`), os endereços MAC distintos e a contagem de pacotes `TX`/`RX`.
4. Use **Emulação → Multiplayer local → Atribuir controles…** para atribuir controles a J1 e J2, e **Desconectar segundo DS** para encerrar a segunda instância e voltar ao DS 1 (salvando a bateria do DS 1).

#### Limitações conhecidas do sem fio local do DS (`DsWireless`)

- Implementação própria baseada na documentação pública do **GBATEK** (`DsWireless`), transferindo quadros sem criptografia no mesmo processo entre os buffers Wi-Fi dos dois ARM7.
- Suporta endereços MAC locais distintos (`00:09:BF:00:00:01` e `00:09:BF:00:00:02`), slots `W_TXBUF_LOC1..3`, quadros de **Beacon** (`W_TXBUF_BEACON`), quadros multiplayer pai→filho (`W_TXBUF_CMD`) com resposta automática (`W_TXBUF_REPLY1`/`2`), controle de energia (`W_POWERFORCE`/`W_POWERSTATE`/`W_RF_STATUS`) e temporizador de 64 bits (`W_US_COUNT`/`W_US_COMPARE` IRQ bit 14).
- **Ainda pendente / não verificado:** temporização exata de rádio/canais RF, criptografia WEP, busca/pareamento completo de jogos comerciais (Download Play / Multi-Card), modo infraestrutura/Nintendo WFC e validação ao vivo com jogos comerciais de DS.
- Save states e rewind ficam desativados enquanto os dois DS estão conectados.

### Nintendo 64 (até 4 jogadores)

1. Abra **Emulação → Multiplayer local → Atribuir controles…**. Apenas a porta 1 começa conectada por padrão; marque **Conectado** nas portas 2 a 4 conforme necessário.
2. Atribua um controle físico distinto por jogador (ou **Somente teclado**).
3. Escolha o acessório por porta: **Nenhum**, **Controller Pak (32 KiB)** ou **Rumble Pak**.
4. A conexão e o acessório de cada porta são salvos em `~/.emulador/desktop.properties`; os 4 Controller Paks são persistidos no save de cada ROM.

### Nintendo GameCube (até 4 jogadores)

1. Abra **Emulação → Multiplayer local → Atribuir controles…** e marque **Conectado** nas portas 2 a 4 que desejar usar.
2. Atribua um gamepad Bluetooth/USB diferente a cada porta (identificação estável por GUID + número de série) com suporte independente a analógico principal, C-stick e gatilhos L/R por porta.

---

## Multiplayer online experimental (Netplay TCP)

O TouEmu implementa uma sala direta **lockstep** via TCP (protocolo `TOUN` revisão `2`) para dois jogadores (**anfitrião = Jogador 1**, **convidado = Jogador 2**). Os dois lados precisam possuir as próprias cópias das ROMs.

### Como criar ou entrar em uma sala

1. Abra a mesma ROM nos dois computadores (**NES**, **N64** ou **GameCube**). Para **GBA** ou **GB/GBC**, abra o primeiro cartucho e conecte o segundo via **Emulação → Multiplayer local → Abrir segundo cartucho…** na **mesma ordem** nos dois lados.
2. No anfitrião, acesse **Emulação → Netplay experimental → Criar sala…**, escolha a porta TCP (padrão **`27886`**, alinhado entre desktop e Android) e o atraso de entrada (**`0` a `12` quadros**, padrão **`3`**).
3. No convidado, acesse **Entrar por IP…**, informe o IP do anfitrião (use `127.0.0.1` para teste local no mesmo computador) e a mesma porta TCP.
4. Confira no rodapé o jogador (`J1`/`J2`), o atraso negociado e eventuais esperas de rede (`esperas rede`). Use **Sair da sala** (ou **Cancelar conexão** enquanto aguarda) para retornar à sessão local.

### Verificações automáticas da sala

Na abertura (`NetplayProtocol.negotiate`), a sala verifica e **recusa** a conexão em caso de divergência em qualquer item abaixo:

- **Revisão do protocolo** (`TOUN` rev `2`) e **versão do TouEmu** (ex.: `1.0.0`, sincronizada automaticamente entre desktop `touemu-version.properties` e Android `PackageInfo.versionName`);
- **Sistema operacional, arquitetura e endianness** (`os/arch/byteOrder`);
- **Console e SHA-256 exato dos cartuchos** (incluindo os dois cartuchos na ordem correta no cabo link e o cartucho interno quando carregado de `.zip`);
- **Calendário nativo** no cabo link GBA;
- **Assinatura do estado inicial** (`initialState`) no quadro 0.

Durante a partida, a cada **`60` quadros**, os dois lados trocam a assinatura do estado (estado completo da máquina no NES; estados nativos + agendamento serial no cabo link GBA/GBC; framebuffer + bateria + portas/acessórios no N64 e GameCube). Se houver divergência, a partida é interrompida imediatamente com o número do quadro divergente.

### Limitações conhecidas do Netplay

- **Sem rollback:** utiliza sincronização lockstep com atraso fixo configurável (`0–12` quadros). Se a rede atrasar, o emulador aguarda o quadro remoto antes de avançar.
- **Conexão direta TCP sem relay/NAT/criptografia:** requer porta TCP acessível ao convidado (redirecionamento de porta ou VPN/LAN); não possui servidor de salas, descoberta automática, autenticação nem criptografia TLS.
- **Mesma plataforma e versão exigidas:** não há garantia de cross-play entre arquiteturas/SOs diferentes (`Linux ↔ Windows` ou `Desktop ↔ Android` são recusados por segurança de determinismo).
- **Controles e funções durante a sala:** pausa, reset, rebobinagem, save states, gravação e avanço rápido ficam desativados durante a partida online; volume/mudo locais continuam disponíveis.
- **N64 e GameCube online:** transferem botões e analógico principal (sem C-stick/gatilhos analógicos no protocolo rev `2`), usam verificação visual/bateria/portas (que pode detectar divergências internas apenas quando refletem no vídeo ou save), e ao sair os dados de bateria online substituem a cópia local.
- **DS e 3DS online:** permanecem **indisponíveis** (exigem determinismo de 2 núcleos/wireless/serviços e protocolo específico de rede).
- **Status de validação:** loopback TCP (`127.0.0.1`) verificado por testes automatizados no Linux em **NES**, **GBA/GBC link**, **N64** e **GameCube** com ROMs sintéticas; partidas em internet pública, Windows, Android e jogos comerciais estão **não verificadas**.

[Estado do projeto](ESTADO-DO-PROJETO.md) · [Entrada e controles](ENTRADA.md) · [Controles Bluetooth](CONTROLES-BLUETOOTH.md)
