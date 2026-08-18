import { useEffect, useState } from 'react';
import { session } from './api';
import { Login } from './pages/Login';
import { Home } from './pages/Home';
import { SalePage } from './pages/SalePage';
import { Admin } from './pages/Admin';

function useHash() {
  const [hash, setHash] = useState(location.hash);
  useEffect(() => {
    const on = () => setHash(location.hash);
    addEventListener('hashchange', on);
    return () => removeEventListener('hashchange', on);
  }, []);
  return hash;
}

export function App() {
  const hash = useHash();
  const [user, setUser] = useState(session.user);
  const sale = hash.match(/^#\/sale\/(\d+)/);
  const isAdmin = hash.startsWith('#/admin');

  return (
    <div className="shell">
      <header className="topbar">
        <a href="#/" className="brand">Queue<span>X</span></a>
        <nav>
          <a href="#/admin" className={isAdmin ? 'active' : ''}>Admin</a>
          {user && (
            <button className="link" onClick={() => { session.clear(); setUser(null); }}>
              {user.username} · log out
            </button>
          )}
        </nav>
      </header>
      <main>
        {isAdmin ? <Admin />
          : !user ? <Login onLogin={() => setUser(session.user)} />
          : sale ? <SalePage saleId={Number(sale[1])} />
          : <Home />}
      </main>
    </div>
  );
}
