# Contribuir

O que mais ajuda agora é testar em PCs e celulares de verdade e [contar como foi](https://github.com/goatdolove/lume/issues/new/choose), mesmo quando deu tudo certo.

## Código

- Prioridade, nesta ordem: desempenho do jogo, estabilidade, qualidade do vídeo, tamanho do arquivo, compatibilidade, facilidade.
- Leia [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) antes de mexer em captura, sincronismo ou contêiner.
- Nada está pronto sem teste que rodou. O que falta provar em aparelho real fica em [docs/TESTING.md](docs/TESTING.md).
- Número de desempenho vem com o PC, o jogo e o método ([docs/PERFORMANCE.md](docs/PERFORMANCE.md)).
- Nenhum quadro passa pela CPU no caminho normal, e o gravador não aloca por quadro.
- Sem injeção em jogos e sem conexão de rede.
- Toda falha aparece para o usuário com uma frase que diz o que fazer.
- Frase nova na interface precisa das duas línguas. Um teste acusa se faltar.

```
cargo test -p lume-core -p lume                      # Linux ou Windows; precisa do ffmpeg
cargo clippy -p lume -p lume-rec --target x86_64-pc-windows-gnu
python scripts/smoke.py target/release/lume-rec.exe --audio     # no Windows
cd android && ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

Ao enviar código, você concorda em distribuí-lo sob a GPL-3.0.
