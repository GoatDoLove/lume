# Marca

**Lume** é luz, fogo, brilho. O símbolo são barras de som com a do meio acesa: o momento que ficou. A forma do conjunto lembra uma chama.

Na tela inicial, o próprio ícone é o botão de gravar.

| Arquivo | Uso |
|---|---|
| `icone-app.svg` | Ícone com fundo, 32 px ou mais |
| `icone-16.svg` | Redesenhado para 16 a 24 px, com três barras em pixels inteiros |
| `simbolo.svg` | Só as barras, sobre fundo escuro |
| `simbolo-mono.svg` | Uma cor só: impressão, carimbo, fundo difícil |
| `logotipo-escuro.svg`, `logotipo-claro.svg` | Símbolo e nome, para fundo escuro ou claro |
| `bandeja-*.svg` | Área de notificação: ocioso, gravando, pausado, replay ligado. Cada um tem uma forma, não só uma cor |

## Cores

| Nome | Hex | Uso |
|---|---|---|
| tinta | `#15101F` | barras do ícone, texto sobre fundo claro |
| noite | `#0F0B18` | fundo |
| painel | `#171122` | superfícies |
| lavanda | `#B49CFF` | destaque; o texto sobre ela é noite |
| violeta | `#7C5CFC` | base do degradê |
| neve | `#F6F2FF` | texto, barra acesa |
| lilás | `#B9AFD0` | texto secundário |
| ao vivo | `#FF5470` | gravando |

O usuário pode trocar a lavanda por rosa, azul, verde ou âmbar na interface. O ícone não muda.

Letra: **Outfit** (SIL Open Font License, em `crates/app/ui/fonts`). Os SVGs não dependem dela.

- `python brand/gerar.py brand` recria os SVGs.
- `node scripts/icons.js` recria o `.ico` do Windows.

O nome e o símbolo identificam este projeto. A licença do código permite modificar e distribuir; uma versão modificada deve usar outro nome.
