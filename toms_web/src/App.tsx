import { useState } from 'react';
import { createBrowserRouter, RouterProvider, Routes, Route, Link, useLocation } from 'react-router-dom';
import { LayoutDashboard, Map as MapIcon, BarChart3, History, Users, Bus, LogOut, CreditCard, FileText, KeyRound, Menu, Smartphone, X } from 'lucide-react';
import RouteBuilder from './pages/RouteBuilder';
import DashboardHome from './pages/DashboardHome';
import AnalyticsHome from './pages/AnalyticsHome';
import AuditLogs from './pages/AuditLogs';
import ConductorsList from './pages/ConductorsList';
import FleetManager from './pages/FleetManager';
import ReturnMachines from './pages/ReturnMachines';
import Phones from './pages/Phones';
import CardRegistry from './pages/CardRegistry';
import FareSettings from './pages/FareSettings';
import ReceiptView from './pages/ReceiptView';
import CardEntry from './pages/CardEntry';
import CardDesigner from './pages/CardDesigner';
import Login from './pages/Login';
import { AuthProvider, useAuth } from './lib/auth';
import './index.css';

function Sidebar({ open, onNavigate }: { open: boolean; onNavigate: () => void }) {
  const location = useLocation();
  const { signOut } = useAuth();

  const getLinkStyle = (path: string) => {
    const isActive = path === '/' ? location.pathname === '/' : location.pathname === path || location.pathname.startsWith(`${path}/`);
    return {
      display: 'flex',
      alignItems: 'center',
      gap: '12px',
      padding: '10px 12px',
      minHeight: '40px',
      color: isActive ? 'var(--text-primary)' : 'var(--text-secondary)',
      textDecoration: 'none',
      borderRadius: 'var(--radius)',
      background: isActive ? 'var(--bg-hover)' : 'transparent',
      transition: 'background-color 0.15s ease, color 0.15s ease',
      fontWeight: isActive ? 600 : 400,
      fontSize: '14px',
    };
  };

  return (
    <div id="app-sidebar" className={`glass-panel sidebar${open ? ' sidebar-open' : ''}`}>
      <div style={{ padding: '0 12px 16px 12px', borderBottom: '1px solid var(--border)', marginBottom: '8px' }}>
        <h1 style={{ fontSize: '18px', fontWeight: 600, color: 'var(--text-primary)', fontFamily: 'var(--font-mono)' }}>TOMS</h1>
        <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>Transportation Occupancy Management System</div>
      </div>

      <nav style={{ display: 'flex', flexDirection: 'column', gap: '2px' }}>
        <Link to="/" style={getLinkStyle('/')} onClick={onNavigate}>
          <LayoutDashboard size={16} />
          <span>Fleet Dashboard</span>
        </Link>
        <Link to="/routes" style={getLinkStyle('/routes')} onClick={onNavigate}>
          <MapIcon size={16} />
          <span>Route Builder</span>
        </Link>
        <Link to="/vehicles" style={getLinkStyle('/vehicles')} onClick={onNavigate}>
          <Bus size={16} />
          <span>Fleet Manager</span>
        </Link>
        <Link to="/return-machines" style={getLinkStyle('/return-machines')} onClick={onNavigate}>
          <KeyRound size={16} />
          <span>Return Machines</span>
        </Link>
        <Link to="/phones" style={getLinkStyle('/phones')} onClick={onNavigate}>
          <Smartphone size={16} />
          <span>Phones</span>
        </Link>
        <Link to="/conductors" style={getLinkStyle('/conductors')} onClick={onNavigate}>
          <Users size={16} />
          <span>Conductors Directory</span>
        </Link>
        <Link to="/cards" style={getLinkStyle('/cards')} onClick={onNavigate}>
          <CreditCard size={16} />
          <span>Card Registry</span>
        </Link>
        <Link to="/fares" style={getLinkStyle('/fares')} onClick={onNavigate}>
          <FileText size={16} />
          <span>Fare & LTFRB</span>
        </Link>
        <Link to="/analytics" style={getLinkStyle('/analytics')} onClick={onNavigate}>
          <BarChart3 size={16} />
          <span>Revenue Analytics</span>
        </Link>
        <Link to="/audit" style={getLinkStyle('/audit')} onClick={onNavigate}>
          <History size={16} />
          <span>Audit Logs</span>
        </Link>
      </nav>

      <div style={{ marginTop: 'auto', paddingTop: '24px', borderTop: '1px solid var(--border)' }}>
        <button onClick={signOut} style={{ ...getLinkStyle('/signout'), background: 'transparent', border: 'none', cursor: 'pointer', width: '100%' }}>
          <LogOut size={16} />
          <span>Sign out</span>
        </button>
      </div>
    </div>
  );
}

function AdminShell() {
  const { signedIn } = useAuth();
  const [menuOpen, setMenuOpen] = useState(false);
  if (!signedIn) return <Login />;

  return (
    <div className="app-shell">
      <div className="mobile-bar glass-panel">
        <button
          type="button"
          aria-label={menuOpen ? 'Close menu' : 'Open menu'}
          aria-expanded={menuOpen}
          aria-controls="app-sidebar"
          onClick={() => setMenuOpen((o) => !o)}
        >
          {menuOpen ? <X size={22} /> : <Menu size={22} />}
        </button>
        <strong style={{ fontFamily: 'var(--font-mono)', fontWeight: 600 }}>TOMS</strong>
      </div>
      {/* A mouse shortcut only; the menu button is the keyboard way to close. */}
      {menuOpen && <div className="sidebar-backdrop" aria-hidden="true" onClick={() => setMenuOpen(false)} />}
      <Sidebar open={menuOpen} onNavigate={() => setMenuOpen(false)} />
      <div className="app-content">
        <Routes>
          <Route path="/" element={<DashboardHome />} />
          <Route path="/routes" element={<RouteBuilder />} />
          <Route path="/conductors" element={<ConductorsList />} />
          <Route path="/vehicles" element={<FleetManager />} />
          <Route path="/return-machines" element={<ReturnMachines />} />
          <Route path="/phones" element={<Phones />} />
          <Route path="/cards" element={<CardRegistry />} />
          <Route path="/cards/designer" element={<CardDesigner />} />
          <Route path="/fares" element={<FareSettings />} />
          <Route path="/analytics" element={<AnalyticsHome />} />
          <Route path="/audit" element={<AuditLogs />} />
        </Routes>
      </div>
    </div>
  );
}

function AllRoutes() {
  return (
      <AuthProvider>
        <Routes>
          {/* Public passenger routes (no admin auth required) */}
          <Route path="/receipt/:token" element={<ReceiptView />} />
          <Route path="/receipt/inactive" element={<ReceiptView />} />
          <Route path="/r/:cardUuid" element={<CardEntry />} />

          {/* Admin Management routes */}
          <Route path="/*" element={<AdminShell />} />
        </Routes>
      </AuthProvider>
  );
}

// A data router, because only that can ask before leaving a page with unsaved changes (useBlocker, Route Builder).
const router = createBrowserRouter([{ path: '*', element: <AllRoutes /> }]);

function App() {
  return <RouterProvider router={router} />;
}

export default App;
