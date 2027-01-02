# Política de Marca do TouEmu

> **Status:** **Ativa** (aprovada por **SilvioSFS** e referenciada no [README.md](../README.md)).

---

## 1. Princípio geral: código livre (MIT), marca clara

O código-fonte do **TouEmu** é publicado sob a **[Licença MIT](../LICENSE)** (`Copyright (c) 2026 SilvioSFS`). Qualquer pessoa pode baixar, estudar, modificar, fazer fork e distribuir o código livremente — inclusive para fins comerciais — sem precisar pedir permissão.

Porém, **a Licença MIT concede direitos de direito autoral sobre o código, não direitos de marca**. Esta política existe por um motivo simples: garantir que quem baixar o **TouEmu** saiba com segurança se está instalando a versão oficial ou uma versão modificada (fork) feita por outra pessoa.

---

## 2. O que faz parte da marca oficial

Os elementos abaixo identificam a distribuição oficial mantida por **SilvioSFS**:

1. **Nome:** **TouEmu** (incluindo variações que sugiram vínculo oficial, como *"TouEmu Oficial"*, *"TouEmu Pro"* ou *"TouEmu Plus"*).
2. **Slogan:** **"TouEmu, o emulador da nostalgia"**.
3. **Ícones e logotipos oficiais:** [touemu-icon.png](../ui/src/main/resources/org/emu/ui/art/touemu-icon.png), [touemu-icon.ico](../ui/src/main/resources/org/emu/ui/art/touemu-icon.ico), [touemu.png](../android/app/src/main/res/drawable-nodpi/touemu.png), [touemu-logo.png](../ui/src/main/resources/org/emu/ui/art/touemu-logo.png) e as variantes com o wordmark `"TouEmu"` embutidas em `n64.json` e `nds.json` (inventariadas em [ATIVOS.md](ATIVOS.md)).

---

## 3. O que você PODE fazer livremente (sem pedir autorização)

- **Fazer fork e criar sua própria versão:** modificar, renomear e distribuir o software (gratuitamente ou comercialmente) usando **outro nome**, **outro ícone/logotipo** e **outro identificador de aplicativo** (por exemplo, seu próprio `applicationId` no Android e nome de pacote no `.deb`/`.exe`).
- **Compilar e redistribuir cópias não modificadas** do código oficial (por exemplo, para uso pessoal ou empacotamento fiel em uma distribuição Linux), desde que não altere o código nem apresente o pacote como mantido oficialmente por `SilvioSFS`.
- **Dar crédito factual (uso nominativo):** escrever no seu README, site ou tela *Sobre* frases verdadeiras como *"Baseado no TouEmu"* ou *"Fork do TouEmu (licença MIT)"*, deixando claro que se trata de um projeto independente.
- **Preservar os avisos obrigatórios da MIT:** manter `Copyright (c) 2026 SilvioSFS` e o texto da Licença MIT em `LICENSE` e na seção de licenças (isso é exigido pela MIT e não viola a marca).
- **Falar sobre o projeto:** usar o nome e capturas de tela do TouEmu em tutoriais, análises, vídeos, blogs e artigos técnicos.

---

## 4. O que NÃO é permitido sem autorização prévia por escrito

- Distribuir **versões modificadas** (`.deb`, `.exe`, `.apk`, lojas de aplicativos ou sites) usando o nome **TouEmu** ou os **ícones/logotipos oficiais**.
- Publicar um fork sugerindo que é oficial, patrocinado, aprovado ou mantido por `SilvioSFS`.
- Reutilizar o identificador Android oficial (`org.emu`) em um fork publicado em lojas ou repositórios públicos (além de conflito de marca, causa conflito de assinatura/instalação com o TouEmu oficial).

---

## 5. Regra para o slogan (`"TouEmu, o emulador da nostalgia"`)

- O slogan **"TouEmu, o emulador da nostalgia"** acompanha exclusivamente a identidade oficial do TouEmu.
- **Versões modificadas (forks)** devem definir seu próprio slogan (ou omiti-lo) na tela inicial, na janela *Sobre*, nos metadados dos instaladores e no `README.md`.
- **Citação factual permitida:** mencionar o slogan entre aspas em textos descritivos ou créditos (por exemplo: *"derivado do TouEmu — 'o emulador da nostalgia'"*) é permitido, desde que não seja usado como slogan próprio do fork.

---

## 6. Checklist rápido para quem forkar o TouEmu

1. Escolha um **nome próprio**, um **ícone/logotipo próprio** e um **slogan próprio** (no Marco 6, o script `tools/rebrand` automatizará essa troca com simulação `--dry-run`).
2. Troque o `applicationId` do Android (`org.emu`) e o nome do pacote dos instaladores desktop.
3. Mantenha intactos o arquivo [LICENSE](../LICENSE) (MIT, `Copyright (c) 2026 SilvioSFS`), [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) e as licenças de terceiros (`mGBA`, `blip_buf`, `inih`, `binjnes`, `LWJGL`, `Pixelify Sans` `OFL.txt`).
4. Adicione uma frase simples de crédito (ex.: *"Baseado no código-fonte do TouEmu sob licença MIT"*).

---

## 7. Resumo incluído no `README.md`

O resumo adotado na seção de licença do [README.md](../README.md) segue o texto abaixo:

```markdown
### Marca e versões modificadas (forks)

A licença MIT libera integralmente o código-fonte do projeto, mas **não concede direitos de marca**.
Qualquer pessoa pode fazer fork, modificar e distribuir a sua própria versão livremente — inclusive
comercialmente — desde que **use outro nome, outro ícone/logotipo e outro slogan** (não reutilize o
nome **TouEmu**, os ícones oficiais nem o slogan *"TouEmu, o emulador da nostalgia"* como identidade
de versões modificadas, para evitar confusão com a versão oficial). Referências factuais como
*"Baseado no TouEmu (MIT)"* são sempre bem-vindas. Consulte a política completa em
[docs/MARCA.md](docs/MARCA.md).
```
