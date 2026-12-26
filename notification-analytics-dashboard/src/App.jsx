import { useCallback, useEffect, useState } from "react";

const API = import.meta.env.VITE_API_BASE_URL || "http://localhost:8080";
const number = value => new Intl.NumberFormat().format(Number(value || 0));
const percent = value => value == null ? "—" : Number(value).toFixed(1) + "%";

function useReports(days, auth, refreshKey) {
  const [reports, setReports] = useState({ overview:null, daily:[], providers:[], attempts:[], sla:[] });
  const [state, setState] = useState("loading");
  const [error, setError] = useState("");

  const load = useCallback(async signal => {
    setState("loading");
    setError("");
    const headers = auth ? { Authorization:"Basic " + btoa(auth.username + ":" + auth.password) } : {};
    const names = ["overview","daily","providers","attempts","sla"];
    try {
      const values = await Promise.all(names.map(async name => {
        const response = await fetch(API + "/api/notification-analytics/" + name + "?days=" + days,{headers,signal});
        if (!response.ok) throw new Error(name + " returned HTTP " + response.status);
        return response.json();
      }));
      setReports({overview:values[0],daily:values[1],providers:values[2],attempts:values[3],sla:values[4]});
      setState("success");
    } catch (e) {
      if (e.name !== "AbortError") { setError(e.message || "Unable to load reports"); setState("error"); }
    }
  },[days,auth]);

  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal);
    return () => controller.abort();
  },[load,refreshKey]);

  return {...reports,state,error};
}

function Metric({title,value,note,accent}) {
  return <article className="metric"><span className={"metric-icon "+accent}></span><p>{title}</p><strong>{number(value)}</strong><small>{note}</small></article>;
}

function TrendChart({rows}) {
  if (!rows.length) return <div className="empty">No daily data in this reporting window.</div>;
  const max = Math.max(1,...rows.map(row => Number(row.total || 0)));
  const points = rows.map((row,index) => {
    const x = 24 + index * (652 / Math.max(1,rows.length-1));
    const y = 184 - Number(row.sent || 0) / max * 150;
    return x + "," + y;
  }).join(" ");
  return <div className="chart">
    <svg viewBox="0 0 700 220" role="img" aria-label="Daily sent notification trend">
      {[0,1,2,3].map(i => <line key={i} x1="24" x2="676" y1={30+i*50} y2={30+i*50} className="gridline" />)}
      {rows.map((row,index) => {
        const x = 24 + index * (652 / Math.max(1,rows.length-1));
        const h = Number(row.total || 0) / max * 150;
        return <rect key={row.date} x={x-3} y={184-h} width="6" height={h} rx="3" className="bar" />;
      })}
      <polyline points={points} className="trendline" />
      {rows.map((row,index) => index % Math.max(1,Math.ceil(rows.length/6)) === 0 ?
        <text key={row.date} x={24+index*(652/Math.max(1,rows.length-1))} y="210" textAnchor="middle">{row.date.slice(5)}</text> : null)}
    </svg>
    <div className="legend"><span><i className="sent-dot"></i> Sent</span><span><i className="total-dot"></i> Total workflows</span></div>
  </div>;
}

function Credentials({close,save}) {
  const [username,setUsername] = useState("");
  const [password,setPassword] = useState("");
  return <div className="overlay" onMouseDown={e => e.target === e.currentTarget && close()}>
    <form className="dialog" onSubmit={e => {e.preventDefault();save({username,password});close();}}>
      <div className="dialog-head"><div><label>API CONNECTION</label><h2>Analyst sign in</h2></div><button type="button" onClick={close} className="close">×</button></div>
      <p>Enter the analyst account configured in the Spring Boot analytics service. Credentials remain in this page's memory.</p>
      <label>Username<input required autoComplete="username" value={username} onChange={e=>setUsername(e.target.value)} /></label>
      <label>Password<input required type="password" autoComplete="current-password" value={password} onChange={e=>setPassword(e.target.value)} /></label>
      <div className="dialog-actions"><button type="button" className="secondary" onClick={close}>Cancel</button><button className="primary">Connect</button></div>
    </form>
  </div>;
}

export default function App() {
  const [days,setDays] = useState(30);
  const [auth,setAuth] = useState(null);
  const [showAuth,setShowAuth] = useState(false);
  const [refreshKey,setRefreshKey] = useState(0);
  const {overview,daily,providers,attempts,sla,state,error} = useReports(days,auth,refreshKey);
  const refresh = () => setRefreshKey(v => v+1);

  return <div className="layout">
    <aside className="sidebar">
      <div className="brand"><div className="brand-symbol">S</div><div><b>SignalOps</b><small>DELIVERY INTELLIGENCE</small></div></div>
      <p className="nav-label">WORKSPACE</p>
      <a className="nav active" href="#overview">▦　 Overview</a>
      <a className="nav" href="#providers">⌁　 Providers</a>
      <a className="nav" href="#reliability">◷　 Reliability</a>
      <a className="nav" href="#sla">⚑　 SLA monitoring</a>
      <div className="sidebar-foot"><span className="shield">◇</span><b>Read-only operations</b><small>Analytics workspace · v1.0</small></div>
    </aside>
    <main className="main">
      <header className="topbar"><div className="crumb">Workspace <span>/</span> <b>Analytics overview</b></div><div className="actions">
        <span className={"connection "+state}><i></i>{state==="success"?"API connected":state==="error"?"Connection issue":"Connecting"}</span>
        <button className="secondary" onClick={()=>setShowAuth(true)}>API credentials</button>
        <button className="primary" onClick={refresh}>↻　Refresh</button>
      </div></header>
      <section className="heading" id="overview"><div><label>NOTIFICATION OPERATIONS</label><h1>Delivery analytics</h1><p>Understand delivery health, provider performance and operational risk.</p></div>
        <div className="range"><label htmlFor="days">REPORTING WINDOW</label><select id="days" value={days} onChange={e=>setDays(Number(e.target.value))}><option value="7">Last 7 days</option><option value="30">Last 30 days</option><option value="90">Last 90 days</option><option value="180">Last 180 days</option><option value="365">Last 365 days</option></select></div>
      </section>
      {error && <div className="error"><b>Unable to load analytics</b><span>{error}. Verify the API URL, CORS policy and analyst credentials.</span><button className="secondary" onClick={refresh}>Retry</button></div>}
      {state==="loading" && !overview && <div className="loading">Loading reports from {API}…</div>}
      <section className="metrics">
        <Metric title="Total workflows" value={overview?.total} note={"Last "+days+" days"} accent="blue"/>
        <Metric title="Sent successfully" value={overview?.sent} note={percent(overview?.sentRatePercent)+" of classified outcomes"} accent="green"/>
        <Metric title="Unknown outcomes" value={overview?.unknown} note="Requires reconciliation" accent="orange"/>
        <Metric title="Retry required" value={overview?.retryRequired} note="Awaiting retry handoff" accent="purple"/>
      </section>
      <section className="grid">
        <article className="panel"><div className="panel-title"><div><label>VOLUME & DELIVERY</label><h2>Daily delivery trend</h2></div><span>Last {days} days</span></div><TrendChart rows={daily}/></article>
        <article className="panel"><div className="panel-title"><div><label>WORKFLOW HEALTH</label><h2>Workflow distribution</h2></div></div>
          {[["Sent",overview?.sent],["Claimed",overview?.claimed],["Ready",overview?.ready],["Dead-letter required",overview?.deadLetterRequired],["Routing required",overview?.routingRequired],["Cancelled",overview?.cancelled]].map(([name,value])=><div className="distribution" key={name}><span>{name}</span><b>{number(value)}</b></div>)}
        </article>
      </section>
      <article className="panel table-panel" id="providers"><div className="panel-title"><div><label>CHANNEL PERFORMANCE</label><h2>Provider comparison</h2><p>Grouped by the provider selected for each workflow.</p></div></div>
        <div className="table-scroll"><table><thead><tr><th>Provider</th><th>Workflows</th><th>Sent</th><th>Unknown</th><th>Retry required</th><th>Sent rate</th></tr></thead><tbody>
          {providers.map(row=><tr key={row.providerName}><td><b>{row.providerName}</b></td><td>{number(row.total)}</td><td className="good">{number(row.sent)}</td><td>{number(row.unknown)}</td><td>{number(row.retryRequired)}</td><td><span className="rate">{percent(row.sentRatePercent)}</span></td></tr>)}
          {!providers.length && <tr><td colSpan="6" className="empty">No provider data available.</td></tr>}
        </tbody></table></div>
      </article>
      <section className="grid lower" id="reliability">
        <article className="panel"><div className="panel-title"><div><label>RETRY BEHAVIOUR</label><h2>Attempt distribution</h2></div></div>
          {attempts.length ? attempts.map(row=><div className="attempt" key={row.attemptCount}><span>{row.attemptCount} {row.attemptCount===1?"attempt":"attempts"}</span><div><i style={{width:(100*row.workflowCount/Math.max(1,...attempts.map(x=>x.workflowCount)))+"%"}}/></div><b>{number(row.workflowCount)}</b></div>):<div className="empty">No attempt data available.</div>}
        </article>
        <article className="panel" id="sla"><div className="panel-title"><div><label>OPERATIONAL RISK</label><h2>SLA alert summary</h2></div></div>
          {sla.length ? sla.map((row,index)=><div className="sla-row" key={row.severity+row.status+index}><b className={"severity "+row.severity.toLowerCase()}>{row.severity}</b><span>{row.status}</span><strong>{number(row.alertCount)}</strong></div>):<div className="empty">No SLA alerts in this window.</div>}
          <p className="note">Alert records are grouped by current status and severity.</p>
        </article>
      </section>
      <footer><span>SignalOps Analytics · Read-only reporting</span><span>{overview?.generatedAt ? "Updated "+new Date(overview.generatedAt).toLocaleString() : "Awaiting data"}</span></footer>
    </main>
    {showAuth && <Credentials close={()=>setShowAuth(false)} save={setAuth}/>}
  </div>;
}
