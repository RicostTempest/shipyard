/// <reference types="vite/client" />

interface RuntimeConfig {
  environment: string;
  apiBase: string;
  marker: string;
}

interface Window {
  RUNTIME_CONFIG?: RuntimeConfig;
}
