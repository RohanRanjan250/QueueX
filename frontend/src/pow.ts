// Proof-of-work: find a solution so sha256(challenge + ":" + solution) starts with `bits` zero bits.
function leadingZeroBits(bytes: Uint8Array) {
  let bits = 0;
  for (const b of bytes) {
    if (b === 0) { bits += 8; continue; }
    return bits + Math.clz32(b) - 24;
  }
  return bits;
}

export async function solve(challenge: string, bits: number, onProgress?: (tries: number) => void) {
  if (bits <= 0) return '';
  const enc = new TextEncoder();
  for (let n = 0; ; n++) {
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', enc.encode(challenge + ':' + n)));
    if (leadingZeroBits(digest) >= bits) return String(n);
    if (n % 2000 === 0) {
      onProgress?.(n);
      await new Promise((r) => setTimeout(r, 0)); // keep the page responsive
    }
  }
}
