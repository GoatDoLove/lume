# Arquitetura

```
lume.exe  (janela, bandeja, atalhos)
   │  JSON, uma linha por mensagem, por stdin/stdout
   ▼
lume-rec.exe  (só existe quando há algo a gravar)
   captura ─► passe de GPU ─► encoder da placa ─► pacotes ─┬─► replay (RAM)
                                                           └─► MP4
   WASAPI ─► linha do tempo ─► mixagem ─► AAC ──────────────┘
```

## Por que dois processos

- Quando o gravador sai, o Windows recupera toda a memória dele, inclusive a de vídeo. Drivers costumam não devolvê-la enquanto o processo vive.
- Se o app travar ou for encerrado, o stdin do gravador fecha; ele salva o arquivo e sai.
- Se o gravador travar, o app avisa e continua de pé.

## Captura

| Situação | Método |
|---|---|
| Jogo em tela cheia, ou tela inteira | Desktop Duplication (DDA) |
| Janela, ou cursor visível pedido | Windows.Graphics.Capture (WGC) |

Se o primeiro método não entrega imagem, o gravador tenta o outro e avisa.

- DDA copia o monitor inteiro. Quando o alvo é um jogo e ele perde o foco, a imagem congela: conversas e e-mails não entram no vídeo.
- Medições públicas discordam sobre o WGC tirar o jogo do *Independent Flip* (o modo de menor latência). Enquanto isso não for medido, tela cheia usa DDA.
- **Não há injeção no jogo.** Ela daria um caminho mais curto até a imagem, mas pode ser bloqueada por anti-cheat e derrubar o jogo.
- NvFBC, o caminho do ShadowPlay, não é oferecido a terceiros em placas GeForce.

## GPU

Um único passe: recorta, reduz e converte BGRA para NV12 (BT.709) direto na textura que o encoder lê. Nada volta para a CPU no caminho normal. Não há compositor de cenas, que é parte do custo do OBS.

## Encoder

Media Foundation. Uma só API atende NVIDIA, AMD e Intel usando o que o driver já instalou, sem FFmpeg. O encoder da placa que captura tem preferência; o da CPU é o último recurso e o usuário é avisado.

- H.264 é o padrão, por abrir em qualquer lugar. HEVC e AV1 são opcionais e recuam se a placa recusar.
- De fábrica: taxa variável com pico limitado, quadro-chave a cada 2 s, sem quadros B. O usuário pode mudar; se o driver recusar o modo pedido, vale a taxa variável.
- Custo desta escolha: menos controle fino que os SDKs de cada fabricante. Eles podem entrar depois atrás da mesma interface.

A textura de cada quadro só é reutilizada quando o encoder a solta de fato: o gravador guarda cada amostra e espera ser o único dono dela. (`MFCreateTrackedSample`, feita para isso, nunca avisou com o encoder por CPU.) Se ele não devolver nada por 8 s, a gravação é fechada com aviso em vez de seguir muda.

Se o encoder da placa falhar antes do primeiro quadro (há driver que aceita a configuração e só então recusa), o da CPU assume no mesmo formato e o usuário é avisado.

Pausado e sem replay, a captura para: a placa não converte nem codifica nada até a volta.

### Quando a CPU codifica

É o caminho dos PCs sem encoder na placa. Cada escolha aqui tira trabalho do processador:

- **Quadro repetido não é codificado.** Na medição ele custou tanto quanto um novo. O vídeo sai com ritmo variável; "Constante" nos Ajustes desliga isso. Tela parada ainda gera 10 quadros por segundo.
- **A leitura da placa atrasa um quadro**, para nunca esperar a placa terminar. Esperar pararia o jogo junto.
- Os buffers de memória são reaproveitados, em vez de pedir 3 MB por quadro.
- **CABAC é ligado** à mão, porque o encoder da Microsoft vem com ele desligado.
- O gravador fica em prioridade normal. Com encoder de placa ele passa à frente do jogo, porque quase não usa CPU.

"Testar este PC" roda este mesmo caminho em cada formato, o mais rápido que dá, e mede ritmo e CPU. Recomenda o melhor formato com pelo menos 50% de folga (30% na placa) e até um terço do PC.

## Quando o PC atrapalha

- Gravando, o PC não dorme e a tela não apaga. Se dormir mesmo assim, o arquivo é fechado ali.
- Mudou a resolução: a captura se refaz. O vídeo mantém o tamanho inicial, com barras se a proporção mudar.
- O jogo foi para outro monitor: a captura troca para WGC.
- Driver de vídeo reiniciou: salva, fecha e avisa.

## Áudio

Tudo em 48 kHz, estéreo. "Som do PC" é tudo que toca, menos o próprio Lume: usa o loopback por processo, que não depende do dispositivo. O loopback comum veio mudo em uma placa virtual (VB-Cable) nos testes, e fica só de reserva.

Cada fonte (PC inteiro ou só o jogo, e microfone) traz o relógio do sistema em cada bloco. A linha do tempo põe cada amostra no instante certo, preenche silêncio e corrige a deriva entre relógios. A mixagem anda 200 ms atrás para esperar blocos atrasados.

A faixa 1 é a mixagem, que qualquer reprodutor toca. Com faixas separadas, jogo e microfone vêm depois.

## Arquivo

MP4 híbrido próprio. Durante a gravação é fragmentado e abre mesmo incompleto. Ao parar, vira MP4 comum sem copiar o vídeo.

- Se o gravador cair, perde-se no máximo o último trecho, de uns 2 s.
- Se faltar luz, também o que o Windows ainda não tinha levado ao disco. O gravador pede isso a cada 10 s.
- Se uma escrita falhar, o arquivo volta ao último trecho bom antes de fechar.

Para dividir a gravação, a parte nova começa em um quadro-chave e a antiga espera só o resto do áudio dela: nenhum quadro se perde entre as duas.

O limite de espaço só mexe em arquivos com a marca do Lume no cabeçalho, nunca em outros vídeos da pasta, nem no mais recente.

## Replay

Guarda em RAM os pacotes já codificados, com limite de tempo e de bytes. Gravação e replay usam a mesma sessão do encoder, então ligar os dois não codifica duas vezes. Nada vai para o SSD até o usuário salvar.

Com a chave ligada, o replay está sempre ligado: sem um jogo em tela cheia à vista, guarda a tela principal inteira, para a partida já começar guardada, em janela ou não. Quando um jogo em tela cheia fica 3 s à frente, a sessão reabre nele; quando ele fecha, volta para a tela. **Gravar** com a sessão na tela abre outra no jogo à frente, porque foi isso que o usuário escolheu gravar. Falhas seguidas esperam 30 s, 1 min, 2 min, até 16 min.

## App

Slint com desenho por software: a janela não disputa a placa de vídeo com o jogo. Fechar a janela destrói a interface; ficam bandeja e atalhos. A janela de frente é consultada uma vez por segundo, e só se gravação automática ou replay estiverem ligados. Sem eles e sem gravação em curso, o temporizador é desligado e o app dorme até um clique ou atalho.

`control.rs` decide tudo: recebe eventos, devolve efeitos, não toca no sistema. Por isso é testado sem Windows.

O pedido original citava Tauri. Foi trocado porque um WebView carrega um navegador inteiro na memória ao lado do jogo.

## Privacidade e segurança

- Nenhuma conexão de rede, conta ou telemetria. O que o app acessa está em [PRIVACY.md](../PRIVACY.md); as proteções, em [SECURITY.md](../SECURITY.md).
- Instala só para o usuário atual, sem administrador e sem serviço em segundo plano.
- Excluir na biblioteca manda para a Lixeira. Desinstalar mantém gravações e ajustes.
- Atualização automática não existe ainda. Só deve entrar com binários assinados.
