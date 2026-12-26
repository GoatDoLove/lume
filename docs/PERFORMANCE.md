# Desempenho

**Ainda não há medição em um jogo real.** Qualquer frase sobre "impacto baixo" é objetivo de projeto, não resultado.

## O que dá para prometer

Testes de terceiros sugerem que Xbox Game Bar e ShadowPlay custam em torno de 1% a 3% do fps em placas atuais, e o OBS bem mais (5% a 19%). Esses números são do LTT Labs, agosto de 2026, e foram vistos **só em resumos de busca**; confira o original antes de citar.

A meta honesta é **empatar com as ferramentas do fabricante** e ficar claramente abaixo do OBS.

## Medidas na CI

A máquina da CI não tem placa de vídeo. Os números servem para notar regressões, não para dizer quanto custa gravar um jogo.

Windows Server 2025, 2 núcleos, tela de 1024×768, dezembro de 2026:

| Situação | Memória privada | CPU |
|---|---|---|
| App com a janela aberta | 7,3 MB | 0% |
| App só na bandeja | 3,7 a 5,0 MB | 0% |
| Gravador, 1024×768 a 30 fps, **vídeo codificado e desenhado pela CPU** | 79 MB | 110% a 147% de um núcleo |

A última linha é o pior caso: sem placa de vídeo, a CPU faz também o papel da GPU. Com o encoder da placa esse trabalho sai da CPU; quanto sobra ainda não foi medido.

Nenhum quadro foi perdido nesses testes. Entre capturar e ter o quadro codificado passaram no máximo 47 ms.

### H.264 na CPU

Encoder da Microsoft, 2 núcleos da CI, cena sintética parecida com jogo, 240 quadros, dezembro de 2026. As máquinas da CI variam entre si, então compare as linhas, não os valores absolutos.

| Formato | Pedido | Saiu | Tempo por quadro | CPU por quadro | PSNR |
|---|---|---|---|---|---|
| 720p60 | 6 Mbps | 4,9 Mbps | 4,8 ms | 8,3 ms | 36,5 dB |
| 1080p60 | 6 Mbps | 5,9 Mbps | 10,3 ms | 17,8 ms | 35,2 dB |
| 1080p60 | 10 Mbps | 8,3 Mbps | 13,1 ms | 18,8 ms | 36,0 dB |

A 60 fps há 16,7 ms por quadro. O encoder sozinho cabe em 1080p60 nesses 2 núcleos, mas ocupa mais de um núcleo inteiro: **com um jogo pesado aberto, não sobra**. Por isso existe o teste do PC.

- Sem nenhuma placa de vídeo, nem integrada, o Windows desenha tudo pela CPU. Nesse caso o caminho completo chegou a 21 fps em 1080p e 44 fps em 720p. É a situação da CI, rara em PCs de uso comum.
- CABAC: +0,1 a +0,5 dB com taxa igual ou menor, por 5% a 10% a mais de CPU.
- Esforço 50 no lugar do mínimo: cerca de +0,2 dB por 25% a 30% a mais de CPU. Por isso o automático usa o mínimo na CPU.

**1080p60 não pode ser garantido em qualquer PC.** Vídeo integrado Intel e AMD costuma ter encoder próprio, e aí o trabalho sai da CPU; isso ainda não foi testado em hardware.

## Como medir de verdade

1. Use o [PresentMon](https://github.com/GameTechDev/PresentMon) e um trecho repetível do jogo, com 60 s ou mais.
2. Compare: sem gravar, Lume gravando, Lume só com replay, ShadowPlay ou AMD, Game Bar, OBS.
3. Mesmo codec, resolução, fps e bitrate em todos.
4. Cinco rodadas de cada, em ordem alternada. Descarte a primeira após abrir o jogo.
5. Anote fps médio, 1% low, 0,1% low, uso de CPU, GPU e VRAM, quadros perdidos no vídeo e o **`PresentMode`**. Se ele passar de `Hardware: Independent Flip` para `Composed: Flip`, o jogador perde latência e VRR mesmo que o fps não mude.
6. Publique junto: placa, CPU, driver, versão do Windows, jogo, ajustes gráficos.

Teste dois casos: fps travado (com folga na placa) e destravado (placa no limite). O segundo é onde o custo aparece.
