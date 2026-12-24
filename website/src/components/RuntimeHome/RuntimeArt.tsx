import styles from './art.module.css'

// Each ribbon is a family of cubic curves. Their common endpoint is the execution core.
function SignalRibbon({ reverse = false }: { reverse?: boolean }) {
  return (
    <g transform={reverse ? 'translate(1440 0) scale(-1 1)' : undefined}>
      {Array.from({ length: 40 }, (_, i) => {
        const t = i / 39
        const lift = reverse ? 85 : 0
        return (
          <path key={i} fill="none" stroke={i % 6 ? 'url(#signal)' : 'url(#light)'}
            strokeWidth={i % 6 ? 1 : 1.6}
            d={`M-30 ${42 + t * 270 + lift}
              C${160 + t * 50} ${70 + t * 220 - lift} ${155 + t * 50} ${346 - t * 210} 380 ${303 - t * 68}
              S535 ${220 + t * 108} 723 ${277 + t * 38}`} />
        )
      })}
      {Array.from({ length: 20 }, (_, i) => (
        <path key={i} fill="none" stroke="url(#signal)" opacity=".45" strokeWidth=".9"
          d={`M-20 ${395 - i * 8} C144 ${110 + i * 3} 300 ${388 + i * 6} 506 ${308 + i * 3} Q620 265 723 300`} />
      ))}
    </g>
  )
}

function GlassLayer({ y, top }: { y: number; top?: boolean }) {
  return (
    <g transform={`translate(720 ${y})`}>
      <path d="M-119 0V17Q-119 23-110 28L-14 80Q0 87 14 80L110 28Q119 23 119 17V0Z"
        fill={top ? 'url(#coreEdge)' : 'url(#glassEdge)'} stroke="#c3eaff" strokeWidth="1.4" />
      <path d="M-110 11Q-128 1-110-10L-14-62Q0-70 14-62L110-10Q128 1 110 11L14 63Q0 70-14 63Z"
        fill={top ? 'url(#coreFace)' : 'url(#glassFace)'} stroke="white" strokeWidth="1.9" />
      <path d="M-109 17L-14 69Q0 76 14 69L109 17" fill="none" stroke="url(#edgeLight)" strokeWidth="1.6" />
      <path d="M-102 5Q-110 0-102-5L-10-55Q0-61 10-55L102-5Q110 0 102 5L10 55Q0 61-10 55Z"
        fill="none" stroke="#fff" opacity={top ? 0.28 : 0.65} />
      {top && (
        <g fill="none" transform="translate(0 1) scale(1 .74) rotate(-14)" strokeWidth="13" strokeLinecap="round">
          <path d="M0 0C-20-27-31-32-45-27C-73-17-67 27-40 29C-21 31-9 11 0 0C20-27 31-32 45-27C73-17 67 27 40 29C21 31 9 11 0 0"
            stroke="#163fbc" opacity=".45" transform="translate(0 4)" />
          <path d="M0 0C-20-27-31-32-45-27C-73-17-67 27-40 29C-21 31-9 11 0 0C20-27 31-32 45-27C73-17 67 27 40 29C21 31 9 11 0 0"
            stroke="white" />
        </g>
      )}
    </g>
  )
}

export default function RuntimeArt() {
  return (
    <svg className={styles.art} viewBox="0 0 1440 478" aria-hidden="true" focusable="false">
      <defs>
        <linearGradient id="signal" x2="1" y2=".25">
          <stop stopColor="#548aff" stopOpacity=".25" />
          <stop offset=".38" stopColor="#398dff" stopOpacity=".56" />
          <stop offset=".73" stopColor="#2e64ff" stopOpacity=".28" />
          <stop offset="1" stopColor="#3ab6fd" stopOpacity=".85" />
        </linearGradient>
        <linearGradient id="light">
          <stop stopColor="white" stopOpacity=".2" />
          <stop offset=".48" stopColor="#fff" />
          <stop offset="1" stopColor="#76edff" stopOpacity=".6" />
        </linearGradient>
        <linearGradient id="coreFace" x1=".35" y1="0" x2=".68" y2=".94">
          <stop stopColor="#81caff" />
          <stop offset=".3" stopColor="#4389ff" />
          <stop offset=".72" stopColor="#2653f7" />
          <stop offset="1" stopColor="#4565ff" />
        </linearGradient>
        <linearGradient id="coreEdge">
          <stop stopColor="#548eff" /><stop offset=".47" stopColor="#1e44dc" />
          <stop offset=".5" stopColor="#538bff" /><stop offset=".54" stopColor="#1731b8" />
          <stop offset=".96" stopColor="#2d5dff" /><stop offset="1" stopColor="#8cc3ff" />
        </linearGradient>
        <linearGradient id="glassFace" x2=".33" y2="1">
          <stop stopColor="#efffff" /><stop offset=".68" stopColor="#75aaff" stopOpacity=".95" />
          <stop offset="1" stopColor="#c0f9ff" />
        </linearGradient>
        <linearGradient id="glassEdge">
          <stop stopColor="#bbddff" /><stop offset=".08" stopColor="#80c6ff" />
          <stop offset=".45" stopColor="#5797ff" /><stop offset=".5" stopColor="#b5ecff" />
          <stop offset=".56" stopColor="#3d67ff" /><stop offset=".93" stopColor="#659dff" />
          <stop offset="1" stopColor="#c4faff" />
        </linearGradient>
        <linearGradient id="edgeLight">
          <stop stopColor="#b8fdff" stopOpacity=".1" /><stop offset=".45" stopColor="#c7ffff" />
          <stop offset=".55" stopColor="#71cdff" /><stop offset="1" stopColor="#fff" stopOpacity=".25" />
        </linearGradient>
        <radialGradient id="halo">
          <stop stopColor="#415fff" stopOpacity=".57" />
          <stop offset=".53" stopColor="#538fff" stopOpacity=".34" />
          <stop offset="1" stopColor="#72aeff" stopOpacity="0" />
        </radialGradient>
        <g id="node" stroke="#fff" strokeWidth="1.5" strokeLinejoin="round">
          <path d="M0-18 18-8 0 2-18-8Z" fill="url(#glassFace)" />
          <path d="M0 2V22L-18 12V-8Z" fill="url(#glassEdge)" />
          <path d="M0 2V22L18 12V-8Z" fill="url(#coreFace)" />
        </g>
        <g id="point">
          <circle r="12" fill="#4786ff" opacity=".14" />
          <circle r="5" fill="#327aff" stroke="white" strokeWidth="2" />
        </g>
      </defs>
      <SignalRibbon />
      <SignalRibbon reverse />
      <ellipse cx="720" cy="334" rx="334" ry="113" fill="url(#halo)" />
      <g fill="none" stroke="#579aff">
        <ellipse cx="720" cy="331" rx="264" ry="98" opacity=".2" strokeDasharray="3 6" />
        <ellipse cx="720" cy="331" rx="203" ry="76" opacity=".34" />
        <ellipse cx="720" cy="331" rx="173" ry="62" opacity=".37" />
      </g>
      {['M-10 137Q92 246 257 247T488 282Q586 322 716 285',
        'M-8 328Q110 243 279 322T584 338L719 280',
        'M728 299Q901 194 1092 270T1452 186',
        'M732 330Q886 370 1055 288T1460 328'].map((d, i) => (
        <g key={d} fill="none">
          <path d={d} stroke="#618bff" opacity=".68" strokeWidth="1.4" />
          <path className={styles.pulse} style={{ animationDelay: `${-1.6 * i}s` }}
            d={d} stroke="#fff" strokeDasharray="58 800" strokeWidth="2.8" strokeLinecap="round" />
        </g>
      ))}
      <use href="#point" x="257" y="247" /><use href="#point" x="490" y="282" />
      <use href="#point" x="376" y="356" /><use href="#point" x="1055" y="288" />
      <use href="#point" x="1235" y="299" /><use href="#point" x="904" y="247" />
      <use href="#node" transform="translate(147 299) scale(.68)" />
      <use href="#node" transform="translate(410 211) scale(.48)" />
      <use href="#node" transform="translate(524 363) scale(.36)" />
      <use href="#node" transform="translate(999 366) scale(.46)" />
      <use href="#node" transform="translate(1130 200) scale(.82)" />
      <use href="#node" transform="translate(1357 332) scale(.4)" />
      <g className={styles.core}>
        <GlassLayer y={293} />
        <GlassLayer y={255} />
        <GlassLayer y={217} top />
      </g>
    </svg>
  )
}
