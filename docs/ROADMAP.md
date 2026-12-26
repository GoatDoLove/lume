# Roteiro

## 0.1: agora
Gravador, replay, app, instalador. Falta provar em PCs reais.

## 0.2: provar em hardware
Nada novo entra antes disto.
1. Gravar em uma placa NVIDIA, uma AMD e uma Intel, inclusive vídeo integrado.
2. Medir o custo em jogos com o método de [PERFORMANCE.md](PERFORMANCE.md), inclusive o `PresentMode` com WGC e DDA.
3. Gravação de 3 horas: sincronismo, memória, quadros perdidos.
4. Notebook com duas placas, dois monitores, tela em HDR.
5. Trocar de fone no meio da gravação; Alt+Tab; suspender o PC.

## 0.3: publicar
- Pesquisa de marca (INPI) e domínio.
- Microsoft Store: o pacote (`scripts/msix.ps1`) sai assinado por ela, sem alerta e sem custo. Falta a conta de desenvolvedor.
- Conferir com advogado as patentes de H.264 e HEVC.
- Atualização assinada.

## Depois
Trocar de perfil sozinho quando o jogo abre, região da tela, corte simples sem recodificar, HDR.
Captura própria da AMD (AMF) e SDKs de cada fabricante, se a medição mostrar ganho.

## Celular
O [Android](../android/README.md) está em 0.1, também sem prova em aparelhos reais. No iOS a gravação de outros apps tem regras próprias e exige Mac, conta de desenvolvedor (US$ 99 por ano) e aparelhos.

## Decidido não fazer
Injeção em jogos, NvFBC, conta obrigatória, envio automático, transmissão ao vivo (o OBS já faz bem).
