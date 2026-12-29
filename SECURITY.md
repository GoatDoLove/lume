# Segurança

Achou uma falha que alguém possa explorar? Não abra um relato público. Use [Security → Report a vulnerability](https://github.com/goatdolove/lume/security/advisories/new): só quem mantém o projeto vê.

Recebe correção a versão mais recente.

## Confira o que você baixou

Baixe só pelo [site](https://goatdolove.github.io/lume/) ou pela [página de versões](https://github.com/goatdolove/lume/releases). Cada arquivo é compilado pelo GitHub a partir deste código, e o GitHub assina uma prova disso:

```
gh attestation verify Lume-instalador.exe -R goatdolove/lume
```

Sem o `gh`, compare a soma do arquivo com a de `SHA256SUMS.txt`, na página da versão. No Windows: `Get-FileHash Lume-instalador.exe`.

## O que protege quem usa

- Nenhuma conexão de rede. No Android, sem a permissão de internet, e um teste reprova o APK que a pedir.
- Nada roda como administrador, e nada é injetado nos jogos.
- Windows: as bibliotecas do sistema só são carregadas da pasta do Windows, e o Control Flow Guard está ligado.
- Android: outros apps só conseguem abrir a tela principal, um vídeo só aparece para eles depois de pronto, e os ajustes não entram na cópia de segurança.
- As bibliotecas usadas são comparadas toda semana com a lista pública de falhas conhecidas.
- As ferramentas da publicação são fixadas por código exato, e a chave do Android só existe durante a compilação.
