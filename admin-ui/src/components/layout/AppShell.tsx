import { NavLink, Outlet } from 'react-router-dom';
import {
  Activity,
  BookOpenCheck,
  ClipboardCheck,
  Eye,
  FileCode2,
  FileSearch,
  Group,
  PackageCheck,
  ScrollText,
  ShieldCheck,
  ShieldHalf,
  ShieldOff,
  Users,
  type LucideIcon,
} from 'lucide-react';
import { useAuth } from '@/auth/AuthProvider';
import type { Entitlements } from '@/auth/session';
import { cn } from '@/lib/utils';
import { UserMenu } from './UserMenu';

interface NavItem {
  to: string;
  label: string;
  icon: LucideIcon;
  end?: boolean;
  /** Approvals and requests are open to approvers; everything else needs read access. */
  approvals?: boolean;
}

const NAV_GROUPS: Array<{ label: string | null; items: NavItem[] }> = [
  { label: null, items: [{ to: '/', label: 'Overview', icon: Activity, end: true }] },
  {
    label: 'Requests',
    items: [
      { to: '/approvals', label: 'Approvals', icon: ClipboardCheck, approvals: true },
      { to: '/requests', label: 'Requests', icon: FileSearch, approvals: true },
    ],
  },
  {
    label: 'Teams and grants',
    items: [
      { to: '/teams', label: 'Teams', icon: Group },
      { to: '/exceptions', label: 'Exceptions', icon: ShieldOff },
      { to: '/resource-exemptions', label: 'Resource exemptions', icon: ShieldHalf },
    ],
  },
  {
    label: 'Policies',
    items: [
      { to: '/policy-configurations', label: 'Policy configuration', icon: ShieldCheck },
      { to: '/policy-bundles', label: 'Policy bundles', icon: FileCode2 },
      { to: '/releases', label: 'Policy releases', icon: PackageCheck },
      { to: '/approval-rules', label: 'Approval rules', icon: Users },
      { to: '/shadow-findings', label: 'Shadow findings', icon: Eye },
    ],
  },
  { label: 'Records', items: [{ to: '/audit', label: 'Audit', icon: ScrollText }] },
];

/** Groups with the entries the caller may open; empty groups are dropped. */
export function visibleNav(e: Pick<Entitlements, 'canRead' | 'canSeeApprovals'>) {
  return NAV_GROUPS.map((g) => ({
    ...g,
    items: g.items.filter((i) => (i.approvals ? e.canSeeApprovals : e.canRead)),
  })).filter((g) => g.items.length > 0);
}

export function AppShell() {
  const { entitlements } = useAuth();
  const groups = visibleNav(entitlements);
  const flat = groups.flatMap((g) => g.items);
  return (
    <div className="flex min-h-screen">
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:absolute focus:left-2 focus:top-2 focus:z-50 focus:rounded focus:bg-surface focus:px-3 focus:py-2"
      >
        Skip to content
      </a>
      <aside className="hidden w-60 shrink-0 flex-col border-r border-border bg-surface md:flex">
        <div className="flex items-center gap-2 px-5 py-4 text-sm font-semibold">
          <BookOpenCheck className="h-5 w-5 text-primary" aria-hidden />
          Governance Admin
        </div>
        <nav aria-label="Main" className="flex flex-1 flex-col gap-0.5 px-3">
          {groups.map((g, gi) => (
            <div key={g.label ?? 'top'} className={cn('flex flex-col gap-0.5', gi > 0 && 'mt-3')}>
              {g.label && (
                <p className="px-2.5 pb-1 text-xs font-medium uppercase tracking-wide text-muted">{g.label}</p>
              )}
              {g.items.map(({ to, label, icon: Icon, end }) => (
                <NavLink
                  key={to}
                  to={to}
                  end={end}
                  className={({ isActive }) =>
                    cn(
                      'flex items-center gap-2 rounded-md px-2.5 py-2 text-sm text-muted hover:bg-surface-2 hover:text-text',
                      isActive && 'bg-surface-2 font-medium text-text',
                    )
                  }
                >
                  <Icon className="h-4 w-4" aria-hidden />
                  {label}
                </NavLink>
              ))}
            </div>
          ))}
        </nav>
        <div className="border-t border-border px-5 py-3 text-xs text-muted">
          <a className="hover:underline" href="/swagger-ui.html" target="_blank" rel="noreferrer">
            OpenAPI
          </a>
        </div>
      </aside>
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex items-center justify-between gap-3 border-b border-border bg-surface px-4 py-2 md:px-6">
          <nav aria-label="Main (compact)" className="flex gap-1 overflow-x-auto md:hidden">
            {flat.map(({ to, label, end }) => (
              <NavLink
                key={to}
                to={to}
                end={end}
                className={({ isActive }) =>
                  cn(
                    'whitespace-nowrap rounded px-2 py-1 text-xs',
                    isActive ? 'bg-surface-2 font-medium' : 'text-muted',
                  )
                }
              >
                {label}
              </NavLink>
            ))}
          </nav>
          <div className="ml-auto">
            <UserMenu />
          </div>
        </header>
        <main id="main" className="flex-1 px-4 py-5 md:px-6">
          <Outlet />
        </main>
      </div>
    </div>
  );
}
