// SPDX-License-Identifier: MIT
package org.emu.ui;

import javax.swing.AbstractButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JTable;
import java.awt.Component;
import java.awt.Container;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class UiText {
    private static final Locale PORTUGUESE = Locale.forLanguageTag("pt-BR");
    private static Locale locale = PORTUGUESE;
    private static final Map<String, String> ENGLISH = read("""
            Arquivo|File
            Emulação|Emulation
            Controles|Controls
            Áudio|Audio
            Tela|Display
            Preferências|Preferences
            Ajuda|Help
            Sobre o TouEmu…|About TouEmu…
            Sobre o TouEmu|About TouEmu
            Idioma|Language
            Temas por console…|Console themes…
            Temas por console|Console themes
            Evolução visual|Visual evolution
            Reduzir movimento|Reduce motion
            Fonte maior|Larger font
            Mostrar FPS|Show FPS
            Dicas de controle|Control hints
            Ajustar janela ao jogo|Fit window to game
            Assistente de BIOS e chaves…|BIOS and keys assistant…
            Assistente de BIOS e chaves|BIOS and keys assistant
            Selecionar pasta da BIOS…|Select BIOS folder…
            Selecionar pasta da BIOS|Select BIOS folder
            Não foi possível salvar a pasta da BIOS|Could not save BIOS folder
            Continuar mesmo assim|Continue anyway
            Não mostrar novamente para este console|Do not show again for this console
            Faltam arquivos de BIOS/firmware do Nintendo DS.|Nintendo DS BIOS/firmware files are missing.
            Dicas: Abrir ROM Ctrl+O · Tela cheia F11 · Configurar controles no menu Controles|Tips: Open ROM Ctrl+O · Fullscreen F11 · Configure controls in Controls menu
            Controles NES: Setas = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Espaço = Pausar · F11 = Tela cheia|NES controls: Arrows = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Space = Pause · F11 = Fullscreen
            Controles GB/GBC: Setas = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Espaço = Pausar · F11 = Tela cheia|GB/GBC controls: Arrows = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Space = Pause · F11 = Fullscreen
            Controles GBA: Setas = D-Pad · Z = A · X = B · A/S = L/R · Enter = Start · Espaço = Pausar · F11 = Tela cheia|GBA controls: Arrows = D-Pad · Z = A · X = B · A/S = L/R · Enter = Start · Space = Pause · F11 = Fullscreen
            Controles DS: Setas = D-Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Toque na tela inferior · Ctrl+Shift+I = Inverter telas|DS controls: Arrows = D-Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Bottom touch screen · Ctrl+Shift+I = Swap screens
            Controles DS (2 instâncias): J1/J2 em Atribuir controles · Toque independente com o mouse nas duas telas inferiores · Ctrl+Shift+I = Inverter|DS controls (2 instances): P1/P2 in Assign controllers · Independent mouse touch on both bottom screens · Ctrl+Shift+I = Swap
            Controles N64: Setas/Analógico = Stick · Z = A · X = B · C = Z-Trigger · Enter = Start · 4 portas em Multiplayer local|N64 controls: Arrows/Stick = Analog · Z = A · X = B · C = Z-Trigger · Enter = Start · 4 ports in Local multiplayer
            Controles GameCube: Stick/Setas = Analógico · Z/X = A/B · C/V = X/Y · A/S = L/R · Enter = Start · 4 portas em Multiplayer local|GameCube controls: Stick/Arrows = Analog · Z/X = A/B · C/V = X/Y · A/S = L/R · Enter = Start · 4 ports in Local multiplayer
            Controles 3DS: Analógico/Setas = Circle Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Tela inferior · F11 = Tela cheia|3DS controls: Stick/Arrows = Circle Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Bottom touch · F11 = Fullscreen
            Nível de geração visual|Visual generation level
            Geração|Generation
            Fonte|Font
            Pixelação|Pixelation
            Profundidade|Depth
            Bisel|Bevel
            Sombra|Shadow
            Brilho|Gloss
            Animação|Animation
            Alto contraste|High contrast
            Tema|Theme
            Retrô (padrão)|Retro (default)
            Retrô|Retro
            Nome do tema|Theme name
            Editar cores…|Edit colors…
            Editar cores do tema|Edit theme colors
            Importar JSON…|Import JSON…
            Exportar JSON…|Export JSON…
            Aplicar|Apply
            Fechar|Close
             (cópia)| (copy)
            Fundo da janela|Window background
            Barra de menus|Menu bar
            Bordas escuras|Dark borders
            Fundo dos menus e do rodapé|Menu and footer background
            Destaque|Accent
            Texto principal|Main text
            Texto secundário|Secondary text
            Contornos|Outlines
            Opção selecionada|Selected menu item
            Avisos|Warnings
            Moldura|Bezel
            Luz da moldura|Bezel highlight
            Detalhes da moldura|Bezel details
            Contorno da tela|Screen surround
            Fundo da tela inicial|Welcome screen background
            Borda do botão inicial|Welcome button border
            O arquivo de tema contém JSON inválido.|The theme file contains invalid JSON.
            O arquivo de tema excede 5 MiB.|The theme file exceeds 5 MiB.
            Digite um nome de tema de até 60 caracteres.|Enter a theme name of up to 60 characters.
            Cada imagem ou fonte do tema deve ter até 1 MiB.|Each theme image or font must be at most 1 MiB.
            Fonte TrueType do tema inválida.|Invalid TrueType font in the theme.
            Biblioteca de jogos|Game library
            Abrir ROM|Open ROM
            Abrir ROM…|Open ROM…
            Biblioteca…|Library…
            Recentes|Recent games
            Nenhum jogo recente|No recent games
            Buscar|Search
            Só favoritos|Favorites only
            Favorito|Favorite
            Marcar favorito|Add to favorites
            Remover favorito|Remove from favorites
            Abrir jogo|Open game
            Adicionar jogo…|Add game…
            Pausar|Pause
            Executar|Run
            Em execução|Running
            Telas do DS|DS screens
            Modo desenvolvedor do DS|DS developer mode
            Modo desenvolvedor do N64|N64 developer mode
            Memória de novos cartuchos do N64|New N64 cartridge save type
            Resolução interna|Internal resolution
            640 × 480 (mais exigente)|640 × 480 (more demanding)
            Tela larga 16:9|Widescreen 16:9
            PIF inválida. O N64 usará a inicialização interna.|Invalid PIF ROM. The N64 will use internal boot.
            Disposição|Layout
            Inverter telas|Swap screens
            Verificar BIOS do DS…|Check DS BIOS…
            Memória de novos cartuchos do DS|New DS cartridge save type
            Confira os arquivos do DS em Arquivo → BIOS.|Check DS files under File → BIOS.
            Pausar ao perder o foco|Pause when unfocused
            Resetar|Reset
            Salvar estado rápido|Quick save state
            Carregar estado rápido|Quick load state
            Estados salvos…|Save states…
            Estados salvos|Save states
            Estado automático|Automatic save state
            Automático|Automatic
            Salvar|Save
            Carregar|Load
            Cancelar|Cancel
            Slot vazio|Empty slot
            O slot está vazio.|This slot is empty.
            Substituir o estado deste slot?|Overwrite this slot?
            Estado incompatível ou corrompido|Incompatible or corrupt state
            Códigos de trapaça…|Cheat codes…
            Trapaças|Cheats
            Lista de códigos deste jogo|Cheat list for this game
            Use um código por linha. Linhas iniciadas por # ficam desativadas.|Enter one code per line. Lines starting with # are disabled.
            Velocidade|Speed
            Avanço rápido (liga/desliga)|Fast forward (toggle)
            Câmera lenta (0,5×)|Slow motion (0.5×)
            Atalho de avanço rápido|Fast-forward shortcut
            Memória da rebobinagem|Rewind memory
            Taxa de avanço rápido|Fast-forward speed
            Áudio no avanço rápido|Fast-forward audio
            Acelerado|Sped up
            Segurar|Hold
            Alternar|Toggle
            Sem limite|Unlimited
            Desligada|Off
            Canais|Channels
            Pulso 1|Pulse 1
            Pulso 2|Pulse 2
            Onda|Wave
            Triângulo|Triangle
            Ruído|Noise
            Som direto A|Direct Sound A
            Som direto B|Direct Sound B
            Mudo|Mute
            Saída indisponível|Output unavailable
            Taxa de amostragem|Sample rate
            Tela cheia|Fullscreen
            Capturar imagem…|Take screenshot…
            Salvar captura de tela|Save screenshot
            Gravar vídeo…|Record video…
            Gravar áudio…|Record audio…
            Encerrar gravação|Stop recording
            Gravação|Recording
            Escala|Scale
            Escala inteira|Integer scaling
            Proporção|Aspect ratio
            Original|Original
            Esticar|Stretch
            Filtro|Filter
            Qualidade gráfica|Graphics quality
            Abra uma ROM para configurar (disponível em GBA, GBC e NES; DS, N64, GameCube e 3DS seguem em desenvolvimento).|Open a ROM to configure (available on GBA, GBC, and NES; DS, N64, GameCube, and 3DS are still in development).
            Melhorada|Enhanced
            Alta|High
            Ajustes avançados…|Advanced settings…
            Preset|Preset
            Nenhum (Original)|None (Original)
            Ampliação suavizada de bordas 2×|Edge-smoothed 2× upscale
            Nenhum|None
            Ampliação de pixel art|Pixel-art upscaler
            Efeito de tela|Screen effect
            Filtro bilinear|Bilinear filter
            Filtragem de texturas 3D|3D texture filtering
            Suavização de bordas (AA)|Anti-aliasing (AA)
            Reduzir qualidade automaticamente quando o FPS cair|Automatically reduce quality when FPS drops
            Salvar para o console |Save for console 
            Salvar apenas para este jogo|Save for this game only
            Usar padrão do console|Use console default
            Pixel perfeito|Pixel perfect
            Suavizado|Smooth
            Grade de LCD|LCD grid
            Paleta GB/GBC|GB/GBC palette
            Verde clássico|Classic green
            Cinza|Grayscale
            Âmbar|Amber
            Multiplayer local|Local multiplayer
            Atribuir controles…|Assign controllers…
            Atribuir controles|Assign controllers
            Abrir segundo cartucho…|Open second cartridge…
            Conectar segundo DS…|Connect second DS…
            Encerrar cabo link|Disconnect link cable
            Desconectar segundo DS|Disconnect second DS
            Não foi possível conectar o segundo DS|Could not connect second DS
            Netplay experimental|Experimental netplay
            Criar sala…|Host room…
            Entrar por IP…|Join by IP…
            Sair da sala|Leave room
            Cancelar conexão|Cancel connection
            Atraso de entrada (quadros)|Input delay (frames)
            IP do anfitrião|Host IP
            Porta TCP|TCP port
            Criar sala experimental|Host experimental room
            Entrar na sala experimental|Join experimental room
            Não foi possível abrir a sala|Could not open room
            Configurar e testar…|Configure and test…
            Remapear…|Remap…
            Desvincular|Unbind
            Restaurar padrões|Restore defaults
            Testar vibração|Test rumble
            Dispositivos|Devices
            Gamepad padrão|Standard gamepad
            Controle genérico|Generic controller
            Mapeamento geral|Default mapping
            Todos|All
            Jogador|Player
            Jogador 1|Player 1
            Jogador 2|Player 2
            Perfil|Profile
            Ação|Action
            Teclado|Keyboard
            Zona morta (%)|Dead zone (%)
            Limiar dos gatilhos (%)|Trigger threshold (%)
            Cima|Up
            Baixo|Down
            Esquerda|Left
            Direita|Right
            Salvar estado|Save state
            Carregar estado|Load state
            Avanço rápido|Fast forward
            Rebobinar|Rewind
            Captura de tela|Screenshot
            Pausar / retomar|Pause / resume
            Abrir / fechar menu|Open / close menu
            Selecionar BIOS do GBA…|Select GBA BIOS…
            Selecionar boot ROM do GBC…|Select GBC boot ROM…
            Selecionar pasta de firmware do DS…|Select DS firmware folder…
            Selecionar pasta de firmware do N64…|Select N64 firmware folder…
            Console experimental|Experimental console
            Escolher ROM do ZIP|Select ROM from ZIP
            Nenhuma ROM aberta|No ROM open
            ROM carregada|ROM loaded
            Pausado|Paused
            Rebobinando|Rewinding
            Avanço sem limite|Unlimited fast forward
            O NES inicia pelo cartucho.|NES boots directly from the cartridge.
            Falha na emulação|Emulation error
            Não foi possível abrir a ROM|Could not open ROM
            Não foi possível abrir o cabo link|Could not open link cable
            Não foi possível carregar a BIOS|Could not load BIOS
            Não foi possível salvar os controles|Could not save controls
            Configuração|Settings
            O idioma será aplicado ao reabrir o TouEmu.|Restart TouEmu to apply the language.
            Selecione uma célula para remapear.|Select a cell to remap.
            Selecione uma célula de entrada. O teclado fica no mapeamento geral.|Select an input cell. Keyboard bindings are in the default mapping.
            Use um botão ou eixo do gamepad padrão (Esc cancela).|Press a standard gamepad button or move an axis (Esc cancels).
            Use um botão, eixo ou direcional do controle genérico (Esc cancela).|Press a generic controller button or move an axis or D-pad (Esc cancels).
            Pulso de vibração enviado.|Rumble pulse sent.
            Vibração indisponível para os controles selecionados.|Rumble is unavailable for the selected controllers.
            (Esc cancela).|(Esc cancels).
            O arquivo já existe. Substituir?|The file already exists. Overwrite?
            Não foi possível iniciar a gravação|Could not start recording
            Escolha um controle diferente para cada jogador.|Choose a different controller for each player.
            Estado incompleto ou corrompido.|Incomplete or corrupt save state.
            Estado incompatível com a ROM, o sistema ou a versão do TouEmu.|Save state incompatible with this ROM, system or version of TouEmu.
            Tamanho inválido para o estado.|Invalid save state size.
            A lista de códigos excede 64 KiB.|The cheat list exceeds 64 KiB.
            A lista de códigos é muito longa.|The cheat list is too long.
            A gravação atingiu o limite de tamanho.|The recording reached the file size limit.
            A gravação foi interrompida.|The recording was interrupted.
            A gravação foi encerrada porque a fila de escrita ficou cheia.|Recording stopped because the write queue was full.
            Painel de desempenho (gráfico por etapa)|Performance panel (per-stage chart)
            Marcar cena problemática…|Mark problematic scene…
            Marcar cena problemática|Mark problematic scene
            Cena problemática salva|Problematic scene saved
            Áudio abaixo de 90%|Audio below 90%
            Silenciar abaixo de 90% (padrão)|Mute below 90% (default)
            Desacelerar o áudio|Slow down audio
            Deixar como está|Leave as is
            Desempenho|Performance
            Relógio da CPU emulada (GC/3DS)…|Emulated CPU clock (GC/3DS)…
            Modo desenvolvedor|Developer mode
            Painel de diagnóstico…|Diagnostics panel…
            Diagnóstico do controle…|Controller diagnostics…
            Diagnóstico do controle|Controller diagnostics
            Mapear controle…|Map controller…
            Mapear controle|Map controller
            Controle|Controller
            Copiar relatório|Copy report
            Copiar relatório de diagnóstico|Copy diagnostic report
            Relatório copiado para a área de transferência.|Report copied to clipboard.
            Nenhum controle conectado. Conecte por USB ou Bluetooth; esta tela atualiza sozinha.|No controller connected. Connect via USB or Bluetooth; this screen updates automatically.
            Nenhum controle conectado.|No controller connected.
            Conecte um controle por USB ou Bluetooth para mapear.|Connect a controller via USB or Bluetooth to map it.
            Controle desconectado. Reconecte para continuar o mapeamento.|Controller disconnected. Reconnect to continue mapping.
            Pular|Skip
            Desfazer|Undo
            Salvar perfil|Save profile
            Mapeamento concluído|Mapping complete
            Clique em "Salvar perfil" para gravar o perfil deste controle.|Click "Save profile" to store this controller's profile.
            Jogador 3|Player 3
            Jogador 4|Player 4
            Conectado|Connected
            Controller Pak (32 KiB)|Controller Pak (32 KiB)
            Rumble Pak|Rumble Pak
            Teclado e controles sem atribuição|Keyboard and unassigned controllers
            Teclado e controle desconectado|Keyboard and disconnected controller
            Automático + teclado|Automatic + keyboard
            Somente teclado|Keyboard only
            Controle desconectado|Disconnected controller
            Zona morta esq. (%)|Left dead zone (%)
            Zona morta dir. (%)|Right dead zone (%)
            Intensidade da vibração (%)|Rumble intensity (%)
            Licenças…|Licenses…
            Licenças|Licenses
            Copiar texto|Copy text
            Texto copiado para a área de transferência.|Text copied to clipboard.
            """);
    private static final Map<String, String> PREFIXES = read("""
            Carregando |Loading 
            Velocidade |Speed 
            Pressionados: |Pressed: 
            Entradas do controle: |Controller inputs: 
            Controles detectados: |Detected controllers: 
            Pressione uma tecla para |Press a key for 
            Local do jogo: |Game path: 
            Sala experimental · aguardando na porta |Experimental room · listening on port 
            Conectando a |Connecting to 
            Netplay interrompido · |Netplay stopped · 
            Online experimental · |Experimental online · 
            Jogador remoto |Remote player 
            Botão |Button 
            Eixo |Axis 
            Direcional |D-pad 
            Código incompatível: |Incompatible code: 
            Código Game Genie inválido: |Invalid Game Genie code: 
            Use 6 ou 8 letras para Game Genie: |Enter 6 or 8 letters for Game Genie: 
            O núcleo rejeitou o código |The core rejected the code 
            Não foi possível gravar |Could not write 
            Campo de tema desconhecido: |Unknown theme field: 
            Campo de tema inválido: |Invalid theme field: 
            Cor de tema desconhecida: |Unknown theme color: 
            Use uma cor no formato #RRGGBB para |Use a color in #RRGGBB format for 
            A imagem do tema excede |The theme image exceeds 
            """);

    static Locale locale() {
        return locale;
    }

    static void use(String language) {
        locale = "en".equals(language) ? Locale.ENGLISH : PORTUGUESE;
        Locale.setDefault(Locale.Category.DISPLAY, locale);
        javax.swing.JComponent.setDefaultLocale(locale);
    }

    static String text(String value) {
        if (value == null || locale != Locale.ENGLISH) {
            return value;
        }
        String translated = ENGLISH.get(value);
        if (translated != null) {
            return translated;
        }
        for (var entry : PREFIXES.entrySet()) {
            if (value.startsWith(entry.getKey())) {
                return entry.getValue() + " " + value.substring(entry.getKey().length());
            }
        }
        return value;
    }

    static void translate(Component component) {
        if (locale != Locale.ENGLISH) {
            return;
        }
        if (component instanceof AbstractButton button) {
            button.setText(text(button.getText()));
            button.setToolTipText(text(button.getToolTipText()));
        } else if (component instanceof JLabel label) {
            label.setText(text(label.getText()));
        } else if (component instanceof JDialog dialog) {
            dialog.setTitle(text(dialog.getTitle()));
        } else if (component instanceof JTable table) {
            var columns = table.getColumnModel().getColumns();
            while (columns.hasMoreElements()) {
                var column = columns.nextElement();
                column.setHeaderValue(text(String.valueOf(column.getHeaderValue())));
            }
        }
        if (component instanceof JMenu menu) {
            for (Component item : menu.getMenuComponents()) {
                translate(item);
            }
        } else if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                translate(child);
            }
        }
    }

    private static Map<String, String> read(String lines) {
        Map<String, String> translations = new LinkedHashMap<>();
        lines.lines().forEach(line -> {
            int separator = line.indexOf('|');
            translations.put(line.substring(0, separator), line.substring(separator + 1));
        });
        return translations;
    }

    private UiText() { }
}
