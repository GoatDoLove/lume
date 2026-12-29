# Mudanças

## 1.0.0 (não publicada)

Primeira versão, para Windows e Android.

### Windows

- Grava jogo, janela ou tela com o encoder da placa de vídeo pelo Media Foundation; CPU como último recurso.
- H.264, HEVC e AV1; qualquer altura de 240 a 4320 e qualquer taxa de 10 a 240 fps.
- Taxa variável, constante ou qualidade fixa; esforço, perfil, quadro-chave, ritmo dos quadros e prioridade ajustáveis.
- Teste do PC, que mede cada formato e recomenda um.
- Porta de ruído, qualidade do áudio e atalho para silenciar o microfone.
- Dividir em partes, modelo de nome, pasta por jogo, limite de espaço, contagem regressiva, perfis, cor de destaque.
- Painel ao vivo com CPU, memória e taxa do próprio gravador.
- Som do PC ou só do jogo, microfone, faixas separadas.
- Replay instantâneo de 15 s a 20 min na memória. Ligado, fica sempre ligado, sem gravar antes: guarda a tela até aparecer um jogo em tela cheia, e então só o jogo.
- Pausar no mesmo arquivo; parar e salvar quando o disco está acabando.
- MP4 que continua legível se o gravador cair.
- Atalhos globais, gravação automática, avisos sonoros, bandeja, biblioteca.
- Codificando na CPU: CABAC ligado, quadros repetidos não são codificados, leitura da placa sem espera e memória reaproveitada.
- Parado e sem replay nem gravação automática, o app não tem nenhum temporizador ligado.
- Português e inglês; modo simples e avançado.
- Instalador por usuário e versão portátil, sem assinatura digital.
- Pausado e sem replay, a captura para e a placa de vídeo descansa.
- Encoder da placa que falha no primeiro quadro dá lugar ao do processador, com aviso.
- Sem redução de tamanho, a passada de GPU lê um ponto por pixel em vez de quatro.

- Não precisa do Visual C++ Redistributable. Carrega as DLLs do Windows só da pasta do Windows e usa Control Flow Guard.

### Android
- Grava a tela com o som do jogo e o microfone; pausar, parar e salvar pela notificação.
- Replay de 15 a 60 s, com ou sem gravação junto.
- Blocos das configurações rápidas, um para gravar e outro só para o replay; biblioteca com player, compartilhar e excluir.
- H.264, HEVC e AV1 pelo encoder do aparelho; 30 ou 60 quadros por segundo.
- Vídeo interrompido é recuperado ao abrir o app.
- Capturar um app só, com as notificações legíveis: com a tela inteira, o Android 15+ esconde o texto delas.
- Sem a permissão de internet.

### Segurança

- [PRIVACY.md](PRIVACY.md) diz o que o Lume acessa e quando; [SECURITY.md](SECURITY.md), como conferir o arquivo baixado.
- Cada arquivo publicado sai com a prova de origem do GitHub.
- As bibliotecas são comparadas toda semana com a lista pública de falhas conhecidas.
