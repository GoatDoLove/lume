# Lume

Gravador de jogos para Windows (Rust) e Android (Kotlin). Prioridades, nesta ordem: desempenho do jogo, estabilidade, qualidade do vídeo, tamanho do arquivo, compatibilidade, facilidade. Licença GPL-3.0.

Agora é a fase de provar em hardware real: nada novo entra antes dos itens da 0.2 em `docs/ROADMAP.md`.

## Mapa

- `crates/core`: MP4, replay, relógio do som, configuração, protocolo. Sem Windows.
- `crates/rec`: `lume-rec.exe`, o processo que grava.
- `crates/app`: `lume.exe`, janela Slint. `control.rs` é a máquina de estados.
- `android/`: app Android; mapa e comandos em `android/README.md`. `site/`: página do projeto.
- Leia `docs/ARCHITECTURE.md` antes de mexer em captura, sincronismo ou contêiner.

## Comandos

```
cargo test -p lume-core -p lume                      # precisa de ffmpeg no PATH
cargo clippy -p lume -p lume-rec --target x86_64-pc-windows-gnu
cargo build --release -p lume-rec -p lume            # no Windows
python scripts/smoke.py target/release/lume-rec.exe --audio
python scripts/smoke_app.py target/release           # usa a configuração do usuário atual
cd android && ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

`android/e2e/e2e.py` desinstala o Lume do aparelho e apaga os ajustes.

Depois de mexer na interface, olhe as telas que o teste `every_screen_renders` grava em `target/telas/*.ppm`.

## Regras

- Nenhum quadro passa pela CPU no caminho normal, e o gravador não aloca por quadro.
- Sem injeção em jogos, sem NvFBC, sem conexão de rede.
- Falha chega ao usuário por um código em `proto.rs`, traduzido em `Notice` (`ui/app.slint`). Não engula erros.
- Frases da interface do Windows: inglês com `@tr`, português em `lang/pt/LC_MESSAGES/lume.po`. Um teste falha se faltar alguma.
- Nunca chame diálogo ou laço de mensagens dentro de `with(...)`: o estado está emprestado.
- Nada é "pronto" sem teste que rodou; o que falta em aparelho real vai para `docs/TESTING.md`.
- Número de desempenho só com o PC, o jogo e o método (`docs/PERFORMANCE.md`).
