// Doações. Vazio, o site diz que ainda não abriu, em vez de mostrar um botão que não funciona.
// `codigo` e img/pix.svg saem de `python scripts/pix.py`. `links`: outras formas, como { nome: "Ko-fi", url: "https://…" }.
const DOAR = { pix: { codigo: "", nome: "" }, links: [] };

const $ = (s) => document.querySelector(s);
const raiz = document.documentElement;
const calmo = matchMedia("(prefers-reduced-motion: reduce)");

// Quem abre no celular vê primeiro o botão do celular.
if (/Android/i.test(navigator.userAgent)) {
  const [w, a] = ["windows", "android"].map((s) => $(`[data-sistema=${s}]`));
  w.classList.remove("cheio");
  a.classList.add("cheio");
  a.after(w);
}

// A fita: o som do jogo passa da direita para a esquerda; o que ficou para trás de 30 s se apaga.
{
  const tela = $("#fita"), c = tela.getContext("2d");
  const AGORA = 0.82, SEGUNDOS = 30;
  let largura = 0, altura = 0, passo = 0, margem = 0, cor = "", funda = "", visivel = true, brilho = -1e9, inicio = performance.now();

  const medir = () => {
    const d = Math.min(devicePixelRatio || 1, 2), r = tela.getBoundingClientRect();
    largura = r.width; altura = r.height;
    tela.width = largura * d; tela.height = altura * d;
    c.setTransform(d, 0, 0, d, 0, 0);
    passo = Math.max(13, Math.min(26, largura / 58));
    margem = Math.max(innerWidth * 0.05, 20);
    pintar(performance.now());
  };
  const cores = () => {
    const e = getComputedStyle(raiz);
    cor = e.getPropertyValue("--cor"); funda = e.getPropertyValue("--funda");
  };
  // Altura de cada barra: sempre a mesma para o mesmo instante, com trechos calmos e agitados como em uma partida.
  const som = (i) => {
    const n = Math.abs(Math.sin(i * 127.1) * 43758.5453) % 1;
    const luta = 0.5 + 0.5 * Math.sin(i * 0.23) * Math.cos(i * 0.067);
    return 0.06 + (0.12 + 0.88 * luta) * (0.3 + 0.7 * n) * 0.92;
  };
  const barra = (x, h, w) => {
    c.beginPath();
    c.roundRect(x - w / 2, (altura - h) / 2, w, h, w / 2);
    c.fill();
  };
  function pintar(agora) {
    c.clearRect(0, 0, largura, altura);
    const x0 = Math.round(largura * AGORA), w = passo * 0.52;
    const andou = calmo.matches ? 0 : (agora - inicio) / 1000 * ((x0 - margem) / SEGUNDOS) / passo;
    const base = Math.floor(andou), resto = andou - base;
    const lampejo = Math.max(0, 1 - (agora - brilho) / 1400);
    const degrade = c.createLinearGradient(0, altura * 0.1, 0, altura * 0.9);
    degrade.addColorStop(0, cor); degrade.addColorStop(1, funda);
    for (let k = 1; x0 - (k + resto) * passo > -passo; k++) {
      const x = x0 - (k + resto) * passo, guardada = x >= margem;
      c.globalAlpha = guardada ? 1 : 0.16;
      c.fillStyle = degrade;
      const h = Math.max(w, som(base - k) * altura * 0.92);
      barra(x, h, w);
      if (lampejo && guardada) { c.globalAlpha = lampejo; c.fillStyle = "#fff"; barra(x, h, w); }
    }
    c.globalAlpha = 1;
    c.fillStyle = "#fff";
    barra(x0, altura * 0.98, w * 1.15);
  }
  // 30 quadros por segundo bastam, e só com a fita à vista.
  let ultimo = 0, contagem = 0;
  const girar = (t) => {
    if (!visivel || document.hidden) return;
    requestAnimationFrame(girar);
    if (t - ultimo < 31) return;
    ultimo = t;
    if (contagem++ % 15 === 0) cores();
    pintar(t);
  };
  cores();
  medir();
  new ResizeObserver(medir).observe(tela);
  const ligar = () => { if (!calmo.matches) requestAnimationFrame(girar); };
  new IntersectionObserver(([e]) => { const antes = visivel; visivel = e.isIntersecting; if (visivel && !antes) ligar(); }).observe(tela);
  document.addEventListener("visibilitychange", ligar);
  calmo.addEventListener("change", ligar);
  ligar();

  const salvos = $("#salvos");
  $("#salvar").addEventListener("click", () => {
    brilho = performance.now();
    const hora = new Date().toLocaleTimeString("pt-BR");
    const clipe = document.createElement("span");
    clipe.className = "clipe";
    clipe.innerHTML = '<svg viewBox="7 4 342 328" aria-hidden="true"><rect x="7" y="148" width="46" height="96" rx="23"/><rect x="81" y="76" width="46" height="208" rx="23"/><rect fill="#fff" x="155" y="4" width="46" height="328" rx="23"/><rect x="229" y="108" width="46" height="192" rx="23"/><rect x="303" y="174" width="46" height="78" rx="23"/></svg>';
    clipe.append(`Replay das ${hora}, 30 s`);
    salvos.prepend(clipe);
    while (salvos.children.length > 3) salvos.lastChild.remove();
  });
}

// Um grupo de botões em que só um fica ligado.
const escolher = (grupo, aoTrocar) => grupo.addEventListener("click", (e) => {
  const b = e.target.closest("button");
  if (!b) return;
  for (const x of grupo.children) x.ariaPressed = String(x === b);
  aoTrocar(b.dataset);
});

// Memória: quantas barras de 5 MB estão acesas.
const MEDIDAS = {
  1: ["Até 5 MB de memória e 0% do processador.", " Fechado perto do relógio, ele não faz nada até você apertar o atalho."],
  16: ["79 MB, em um PC sem placa de vídeo.", " É o pior caso, porque o processador faz tudo. Com placa de vídeo, a parte pesada vai para ela."],
};
escolher($(".medida .opcoes"), ({ barras }) => {
  $("#memoria").style.setProperty("--acesas", barras);
  const [forte, resto] = MEDIDAS[barras], b = document.createElement("b");
  b.textContent = forte;
  $("#medida").replaceChildren(b, resto);
});

// As telas do PC, cada uma nas duas cores.
const TELAS = {
  gravando: $("#tela img").alt,
  gravacoes: "Lista de gravações do Lume no Windows, com replays e gravações, tamanho e data.",
  codificador: "Ajustes do codificador no modo avançado do Lume no Windows.",
};
escolher($(".janela .opcoes"), ({ tela }) => {
  const [a, b] = $("#tela").children;
  a.src = `img/pc-${tela}-lavanda.webp`;
  b.src = `img/pc-${tela}-turquesa.webp`;
  a.alt = TELAS[tela];
});

// Doação.
{
  const caixa = $("#pix"), { pix, links } = DOAR;
  if (pix.codigo) {
    caixa.innerHTML = '<h3>Doar por Pix</h3><img src="img/pix.svg" width="280" height="280" alt="Código QR do Pix para doar ao Lume"><p></p><button class="botao cheio" type="button">Copiar código Pix</button>';
    caixa.querySelector("p").textContent = `Aponte a câmera do app do banco ou copie o código. Quem recebe: ${pix.nome}.`;
    caixa.querySelector("button").addEventListener("click", async ({ target }) => {
      try {
        await navigator.clipboard.writeText(pix.codigo);
        target.textContent = "Código copiado";
      } catch {
        // Sem acesso à área de transferência: mostra o código para copiar à mão.
        caixa.querySelector("p").textContent = pix.codigo;
      }
    });
  } else if (!links.length) {
    caixa.innerHTML = "<h3>Doações em breve</h3><p>Ainda estamos escolhendo por onde receber. Enquanto isso, testar o Lume e contar o que deu errado já ajuda muito.</p>";
  } else {
    caixa.innerHTML = "<h3>Fazer uma doação</h3>";
  }
  for (const { nome, url } of links) {
    const a = document.createElement("a");
    a.className = "botao"; a.href = url; a.textContent = `Doar pelo ${nome}`;
    caixa.append(a);
  }
}
