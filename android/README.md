# Lume para Android

Gravador de tela e jogos, leve, sem anúncio e sem conexão com a internet. Android 10 ou mais novo.

Grava a tela com o som do jogo (e o microfone, se você quiser), guarda os últimos segundos para salvar depois (replay) e deixa os vídeos em `Movies/Lume`, visíveis na galeria. Tudo se controla pela notificação ou pelos blocos das configurações rápidas, sem sair do jogo: o bloco Lume grava e para; o Lume Replay liga só o replay, sem gravar, e depois salva.

<p><img src="docs/telas/gravar-ocioso.png" width="240" alt="Tela Gravar parada"> <img src="docs/telas/gravando.png" width="240" alt="Gravando"> <img src="docs/telas/gravacoes.png" width="240" alt="Lista de gravações"></p>
<sup>Telas com dados de exemplo.</sup>

## Instalar no celular

1. No celular, baixe o APK pelo [site do Lume](https://goatdolove.github.io/lume/#baixar) ou pela [última versão](https://github.com/goatdolove/lume/releases/latest).
2. Toque no APK. O Android avisa que este app não pode instalar outros: toque em **Configurações**, ligue **Permitir desta fonte** e volte.
3. Se o Play Protect disser que não conhece o app, toque em **Mais detalhes** e **Instalar assim mesmo**. O aviso aparece porque o app não veio da Play Store.
4. Abra o Lume e toque em **Gravar**. O Android pede o microfone (é a permissão que também libera o som do jogo), as notificações e a captura de tela. Se ele perguntar entre um app e a tela inteira, escolha **tela inteira**.
5. O Android 15 ou mais novo esconde o texto das notificações enquanto um app captura a tela inteira. Para continuar lendo as suas, use **Ajustes**, **O que gravar**, **Um app só** e escolha o jogo quando o Android perguntar.

Uma versão nova instala por cima da antiga e mantém os ajustes. Para conferir o arquivo, compare o SHA-256 dele com o de `SHA256SUMS.txt`, na página da versão.

As versões publicadas têm uma chave própria, que não está no repositório. O que você compilar sai com a chave de teste pública (`debug.keystore`), que qualquer pessoa pode usar: um não instala por cima do outro.

## O que o Android não deixa fazer

- Gravar sem perguntar: a permissão de captura vale por uma sessão. Com o replay ligado a sessão fica aberta, e dá para gravar de novo sem outra pergunta.
- Continuar depois de bloquear a tela: do Android 15 em diante o sistema encerra a captura, e o Lume faz o mesmo nos anteriores. Ele salva o que gravou e diz por que parou.
- Gravar a voz dos outros no chat do jogo. Sua própria voz também pode sumir enquanto o chat usa o microfone; o Lume avisa.
- Gravar o som de jogos que bloqueiam a captura, e telas protegidas (banco, filmes), que saem pretas.
- Girar o vídeo no meio do arquivo: no modo automático, girar a tela fecha uma parte e começa outra.

## Mapa do código

| Pasta | O quê |
|---|---|
| `core` | Regras sem Android: estados, escolha do vídeo, relógio do som, arquivo MP4, replay. Testa em qualquer computador. |
| `app/capture` | Serviço e captura: tela → encoder, sem passar pelo processador |
| `app/audio` | Som do jogo e microfone |
| `app/storage` | Arquivos na galeria e recuperação de vídeo interrompido |
| `app/ui` | Telas, notificação, bloco rápido, permissões |
| `probe` | O "jogo" dos testes: cores conhecidas, e clarão com bipe a cada segundo. Não vai no produto. |
| `e2e` | Teste de ponta a ponta por adb e o analisador de vídeo |

## Comandos

Precisa de Java 21 e do SDK do Android (`ANDROID_HOME`). Os testes de vídeo usam o ffmpeg.

```
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease :probe:assembleDebug
python3 -m unittest discover -s e2e          # o analisador e o roteiro, sem aparelho
python3 e2e/apk.py app/build/outputs/apk/release/app-release.apk dist   # permissões do APK final
```

De ponta a ponta, com um emulador ou celular ligado por USB, em inglês. **Desinstala o Lume do aparelho e apaga os ajustes dele**; os vídeos ficam:

```
python3 e2e/e2e.py --app app/build/outputs/apk/release/app-release.apk --probe probe/build/outputs/apk/debug/probe-debug.apk
python3 e2e/e2e.py ... --so replay,girar     # só alguns: gravar pausar replay girar bloquear sistema matar bloco bloco-replay
```

O resultado, os vídeos e, nas falhas, a foto da tela e os registros ficam em `e2e-saida`. Na CI, são os artefatos `e2e-android-29` e `e2e-android-36`.

## O que foi testado, e onde

✅ = passou em 22/12/2026. A última correção, que dá mais tempo aos quadros finais em aparelho lento, só tem teste de unidade; os emuladores ainda não rodaram com ela.

| O quê | Computador | Emulador Android 10 | Emulador Android 16 | Celular real |
|---|---|---|---|---|
| Analisador de vídeo (atraso, cores, travadas, dano) com vídeos de resposta conhecida | ✅ | – | – | – |
| Permissões do APK final, sem INTERNET | ✅ | – | – | – |
| Gravar 10 s: abre, duração, cores, som, atraso do som | – | ✅ | ✅ | ❌ nunca |
| Pausar e continuar | – | ✅ | ✅ | ❌ nunca |
| Replay sem parar a gravação | – | ✅ | ✅ | ❌ nunca |
| Girar a tela | – | ✅ | ✅ | ❌ nunca |
| Bloquear a tela; outro app tomar a captura | – | ✅ | ✅ | ❌ nunca |
| App morto no meio e vídeo recuperado | – | ✅ | ✅ | ❌ nunca |
| Bloco das configurações rápidas | – | ⚠️ passou em uma execução e falhou na seguinte: o vídeo saiu com 14,2 s, e o limite era 13,7 s | ✅ | ❌ nunca |
| Bloco Lume Replay: ligar sem gravar, salvar, encerrar | regras e pedido, com sistema simulado | ❌ nunca | ❌ nunca | ❌ nunca |
| Capturar um app só, com as notificações legíveis | só o pedido ao sistema | – | ❌ nunca | ❌ nunca |

O emulador não tem encoder de vídeo em placa: lá o Lume usa o do processador, em até 720p a 30 quadros, e avisa. O jogo de teste desenha a 15 quadros por segundo no emulador, para sobrar processador; no celular, no ritmo da tela. O atraso de som medido nele inclui o do próprio emulador e não vale para celular.

### Nunca rodou em celular real

Trate como não comprovado: encoders de verdade (Snapdragon, MediaTek, Exynos, Tensor), HEVC e AV1, 60 quadros, custo em um jogo, calor e bateria, som de jogos comerciais, microfone com chat de voz, gravação longa, armazenamento cheio, ligação no meio, e fabricantes que matam apps em segundo plano (Xiaomi e outros).

Primeiro teste em um celular: grave 2 minutos de um jogo e veja se o vídeo está fluido e com o som no lugar; ligue o replay e salve pela notificação; bloqueie a tela gravando; grave 30 minutos e confira o som no final. Se algo falhar, anote a frase do aviso, o modelo e a versão do Android.
