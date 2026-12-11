export interface FrameConfig {
  noKeyboard: boolean;
  tremor: { on: boolean; amp: number };
  screenReader: boolean;
  tabOrder: boolean;
}

export interface SrItem {
  id: number;
  role: string;
  name: string;
  level?: number;
  states: string[];
  flags: string[];
  tag: string;
}

export interface TabInfo {
  count: number;
  warnings: { n: number; reason: string; label: string }[];
}

export interface ProxyError {
  code: string;
  message: string;
}

export interface RemoteTab {
  id: string;
  url: string;
  title: string;
  active: boolean;
  isPopup: boolean;
}

export interface RemoteState {
  sessionId: string;
  url: string;
  title: string;
  status: number | null;
  loading: boolean;
  canGoBack: boolean;
  canGoForward: boolean;
  width: number;
  height: number;
  tabs: RemoteTab[];
  activeTabId: string | null;
}

/** What the page sends as "eval-result" when the check could not run (axe-core missing, a script error). */
export interface EvalFailure {
  error: string;
}
