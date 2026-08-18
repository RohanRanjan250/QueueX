import { useRef, useState } from 'react';

export type Point = { t: number; v: number };

/**
 * One series, one axis, thin 2px line, recessive grid, crosshair + tooltip on hover.
 * The current value is the headline number, so the line never needs a label or legend.
 */
export function LiveChart({ title, unit = '', data, format = (v: number) => v.toLocaleString() }:
  { title: string; unit?: string; data: Point[]; format?: (v: number) => string }) {
  const W = 320, H = 120, L = 36, R = 8, T = 8, B = 18;
  const [hover, setHover] = useState<number | null>(null);
  const ref = useRef<SVGSVGElement>(null);

  const max = niceMax(Math.max(1, ...data.map((d) => d.v)));
  const t0 = data.length ? data[0].t : 0;
  const t1 = data.length ? data[data.length - 1].t : 1;
  const x = (t: number) => L + ((t - t0) / Math.max(1, t1 - t0)) * (W - L - R);
  const y = (v: number) => T + (1 - v / max) * (H - T - B);
  const path = data.map((d, i) => `${i ? 'L' : 'M'}${x(d.t).toFixed(1)},${y(d.v).toFixed(1)}`).join('');
  const last = data[data.length - 1];
  const h = hover !== null ? data[hover] : null;

  function onMove(e: React.MouseEvent) {
    if (!ref.current || data.length < 2) return;
    const box = ref.current.getBoundingClientRect();
    const px = ((e.clientX - box.left) / box.width) * W;
    let best = 0;
    data.forEach((d, i) => { if (Math.abs(x(d.t) - px) < Math.abs(x(data[best].t) - px)) best = i; });
    setHover(best);
  }

  return (
    <figure className="chart">
      <figcaption>
        <span className="chart-title">{title}</span>
        <span className="chart-value mono">{last ? format(last.v) : '–'}<small>{unit}</small></span>
      </figcaption>
      <div className="chart-plot">
        <svg ref={ref} viewBox={`0 0 ${W} ${H}`} onMouseMove={onMove} onMouseLeave={() => setHover(null)}
          role="img" aria-label={`${title}, last ${Math.round((t1 - t0) / 1000)} seconds, now ${last ? format(last.v) : 'no data'}`}>
          {[0, 0.5, 1].map((f) => (
            <g key={f}>
              <line x1={L} x2={W - R} y1={y(max * f)} y2={y(max * f)} className="grid" />
              <text x={L - 6} y={y(max * f) + 3} className="axis" textAnchor="end">{compact(max * f)}</text>
            </g>
          ))}
          <text x={L} y={H - 4} className="axis">-{Math.round((t1 - t0) / 1000)}s</text>
          <text x={W - R} y={H - 4} className="axis" textAnchor="end">now</text>
          {data.length > 1 && <path d={path} className="series" />}
          {h && (
            <g>
              <line x1={x(h.t)} x2={x(h.t)} y1={T} y2={H - B} className="crosshair" />
              <circle cx={x(h.t)} cy={y(h.v)} r={4} className="dot" />
            </g>
          )}
          {/* oversized transparent hit area */}
          <rect x={L} y={0} width={W - L - R} height={H} fill="transparent" />
        </svg>
        {h && (
          <div className="tooltip" style={{ left: `${(x(h.t) / W) * 100}%` }}>
            <b className="mono">{format(h.v)}{unit}</b>
            <span>{new Date(h.t).toLocaleTimeString()}</span>
          </div>
        )}
      </div>
    </figure>
  );
}

function niceMax(v: number) {
  const p = 10 ** Math.floor(Math.log10(v));
  for (const m of [1, 2, 2.5, 5, 10]) if (m * p >= v) return m * p;
  return 10 * p;
}

function compact(v: number) {
  if (v >= 1e6) return +(v / 1e6).toFixed(1) + 'M';
  if (v >= 1e3) return +(v / 1e3).toFixed(1) + 'k';
  return String(+v.toFixed(1));
}
