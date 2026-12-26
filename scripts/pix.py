"""Gera o Pix das doações: site/img/pix.svg e o código para colar em DOAR.pix.codigo, em site/site.js.

Uso: python scripts/pix.py <chave> <nome de quem recebe> <cidade>      (precisa de `pip install segno`)
O nome aparece para quem doa, de qualquer jeito: o banco mostra o do titular da conta.
"""
import os, sys, unicodedata


def crc16(dados):
    """CRC-16/CCITT-FALSE, o que o Banco Central pede no fim do código."""
    r = 0xFFFF
    for b in dados:
        r ^= b << 8
        for _ in range(8):
            r = (r << 1 ^ 0x1021 if r & 0x8000 else r << 1) & 0xFFFF
    return r


def codigo(chave, nome, cidade):
    campo = lambda n, v: f"{n:02}{len(v):02}{v}"
    puro = lambda v, n: unicodedata.normalize("NFKD", v).encode("ascii", "ignore").decode().strip()[:n]
    s = (campo(0, "01") + campo(26, campo(0, "br.gov.bcb.pix") + campo(1, chave)) + campo(52, "0000") + campo(53, "986") + campo(58, "BR")
         + campo(59, puro(nome, 25)) + campo(60, puro(cidade, 15)) + campo(62, campo(5, "***")) + "6304")
    return s + f"{crc16(s.encode()):04X}"


if __name__ == "__main__":
    # Exemplo do manual do Banco Central.
    assert codigo("123e4567-e12b-12d1-a456-426655440000", "Fulano de Tal", "BRASILIA").endswith("63041D3D")
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    import segno
    c = codigo(*sys.argv[1:])
    segno.make(c, error="m", micro=False).save(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "site", "img", "pix.svg"), border=2, unitsize=8)
    print(c)
