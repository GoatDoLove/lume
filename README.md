<p align="center"><img src="brand/simbolo.svg" width="110" alt=""></p>

# Lume

Gravador de jogos para Windows e Android. Grátis, leve, sem conta, sem anúncio e sem acesso à internet.

**[Site e downloads](https://goatdolove.github.io/lume/)** · [Relatar um problema](https://github.com/goatdolove/lume/issues/new/choose) · [Mudanças](CHANGELOG.md)

![Lume gravando no Windows](docs/telas/gravando.png)
<sup>Tela com dados de exemplo.</sup>

- **Replay instantâneo**: guarda os últimos momentos na memória e salva depois da jogada.
- **Leve**: esperando, o app usa até 5 MB de memória e 0% do processador ([como foi medido](docs/PERFORMANCE.md)). Quem codifica o vídeo é a placa.
- **Não perde o que gravou**: se o programa travar ou faltar luz, o que já está no disco ainda abre.
- **Não se conecta à internet.** Sem conta, anúncio ou telemetria.
- Som do jogo e microfone. No Windows, também em faixas separadas.
- Português e inglês.

O Lume está na versão 0.1. Os testes automáticos rodam em Windows sem placa de vídeo e em Android simulado. Veja [o que já foi testado](docs/TESTING.md).

## Usar no Windows

Windows 10 22H2 ou mais novo, 64 bits. [Baixe](https://github.com/goatdolove/lume/releases/latest), abra o jogo e use:

| Atalho | Ação |
|---|---|
| `Alt+F9` | Gravar e parar |
| `Alt+F8` | Pausar e continuar |
| `Alt+F10` | Ligar só o replay, sem gravar; com ele ligado, salvar |

As gravações ficam em `Vídeos\Lume`. Fechar a janela mantém o programa perto do relógio; para sair, use o menu do ícone.

## Usar no Android

Android 10 ou mais novo. Como instalar, e o que o Android não deixa nenhum gravador fazer: [android/README.md](android/README.md).

## Compilar

Windows, com [Rust](https://rustup.rs): `cargo build --release -p lume-rec -p lume`. Os dois executáveis saem em `target\release` e precisam ficar na mesma pasta.

Android, com Java 21 e o SDK: `cd android && ./gradlew :app:assembleRelease`.

| Pasta | O quê |
|---|---|
| `crates/core` | Arquivo MP4, replay, relógio do som, configuração. Não depende do Windows |
| `crates/rec` | O processo que grava: captura, placa de vídeo, encoder, som |
| `crates/app` | Janela, bandeja, atalhos, biblioteca |
| `android` | O app Android, em Kotlin |
| `site` | A página do projeto |

Como funciona por dentro: [Arquitetura](docs/ARCHITECTURE.md) · [Desempenho](docs/PERFORMANCE.md) · [Testes](docs/TESTING.md) · [Roteiro](docs/ROADMAP.md) · [Contribuir](CONTRIBUTING.md)

## Licença

[GPL-3.0](LICENSE). Você pode usar, estudar, modificar e distribuir; quem distribuir uma versão modificada precisa abrir o código dela também. A interface do Windows é feita com [Slint](https://slint.dev).
