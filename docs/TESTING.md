# Testes

## O que roda a cada envio

| Onde | O quê |
|---|---|
| Linux | Contêiner, replay, linha do tempo do áudio, configuração, máquina de estados do app, traduções, desenho e cliques da interface |
| Windows Server 2025, sem placa de vídeo | Gravador e app de verdade: instala, abre, grava pelo atalho global, salva replay, atualiza por cima, desinstala |

O teste do gravador (`scripts/smoke.py`) grava uma janela com cores conhecidas e confere o arquivo com o ffmpeg: duração, fps, cores, decodificação sem erro, sincronismo entre clarão e bipe.

## Verificado no Windows da CI

- Captura de janela (WGC) e de tela cheia e monitor (Desktop Duplication): duração certa, fps constante, erro de cor de no máximo 3 em 255.
- Gravação dividida em partes, ritmo variável, qualidade fixa, modelo de nome, pasta por jogo e teste do PC.
- Pausa, replay com gravação junto, recuo de HEVC para H.264.
- App morto no meio: o gravador salva sozinho. Gravador morto à força: 181 de cerca de 210 quadros recuperados.
- AAC do Windows sem atraso a compensar; som do PC e só do jogo gravados. O bipe do teste chega 45 a 76 ms depois do clarão, o que inclui o atraso do próprio Windows para tocá-lo; quanto disso é do gravador só um teste com câmera ou outro gravador dirá.
- App: janela, bandeja, segunda cópia, atalhos globais, gravação automática, replay, memória.
- Instalador: instala, atualiza com o app aberto, desinstala e mantém a configuração.

Duas revisões independentes do código encontraram 38 problemas, quase todos já corrigidos. Ficou de fora: telas acima de 4096 px sem HEVC na placa caem para a CPU.

## Nunca testado

A CI não tem estes equipamentos. **Trate como não comprovado:**

- Encoders de placa: NVIDIA, AMD e Intel, inclusive vídeo integrado. Todo o caminho assíncrono do Media Foundation. A troca para a CPU quando a placa falha no começo é testada com um encoder quebrado de propósito, não com um driver de verdade.
- Custo em um jogo real; captura de jogos em tela cheia exclusiva; anti-cheat.
- HEVC e AV1 gravados de verdade (o formato foi testado com vídeos do ffmpeg).
- Microfone físico, troca de fone durante a gravação.
- Notebook com duas placas, vários monitores, monitor girado, HDR, 120 fps.
- Gravações longas (o relógio do áudio foi simulado por 2 horas; a gravação real mais longa teve segundos).
- Suspensão do PC, reinício do driver, disco cheio, queda de energia.
- Porta de ruído com voz real, taxa constante, perfis Main e Baseline, prioridades; limite de espaço com a Lixeira de verdade (a escolha dos arquivos é testada, o envio não).
- Editores de vídeo com arquivos de ritmo variável.
- Leitor de tela e telas com escala diferente de 100%.
- Windows 10.

O `Alt+F10` que liga só o replay passou no Wine, com o `lume.exe` cruzado para `x86_64-pc-windows-gnu`, a janela fechada, um programa em janela à frente e um gravador falso no lugar do `lume-rec.exe`: o primeiro toque abre a sessão nessa janela sem gravar, o segundo salva. Com o gravador de verdade no Windows, ainda não rodou: o cenário está em `scripts/smoke_app.py`.

## Primeiro teste em um PC de verdade

1. Instale e abra **Ajustes → Este PC → Testar este PC**. Cada linha diz se o trabalho ficou na *placa de vídeo* ou no *processador*, e quanto sobra.
2. Abra um jogo, `Alt+F9`, jogue 2 minutos, `Alt+F9`. O vídeo abre, está fluido, com som no lugar?
3. Com a janela do Lume fechada e sem gravar nada: no jogo, `Alt+F10` liga o replay (som curto e ícone da bandeja muda), jogue, `Alt+F10` de novo salva. Repita em janela e em tela cheia. Pela bandeja: "Ligar só o replay", "Salvar replay", "Desligar replay".
4. Repita com o jogo em tela cheia e em janela sem bordas.
5. Grave 1 hora. O som ainda está sincronizado no final?
6. Meça como em [PERFORMANCE.md](PERFORMANCE.md).

Se algo falhar, anote a mensagem do rodapé, a placa de vídeo e a versão do Windows.
