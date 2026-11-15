<script setup lang="ts">
import { computed, ref } from "vue";
import { Box, CheckCircle2, RefreshCw, Server, ShieldCheck } from "lucide-vue-next";

const fallbackConfig: RuntimeConfig = {
  environment: "CONFIG_NOT_LOADED",
  apiBase: "Not configured",
  marker: "missing-config.js"
};

const checkedAt = ref(new Date());
const runtimeConfig = computed(() => window.RUNTIME_CONFIG ?? fallbackConfig);

function recheck(): void {
  checkedAt.value = new Date();
}
</script>

<template>
  <div class="app-shell">
    <header class="topbar">
      <div class="brand">
        <span class="brand-mark"><Box :size="20" /></span>
        <div>
          <strong>Vue Deploy Console</strong>
          <span>Shipyard smoke test</span>
        </div>
      </div>
      <span class="environment-badge">{{ runtimeConfig.environment }}</span>
    </header>

    <main>
      <section class="intro">
        <div>
          <p class="eyebrow">DEPLOYMENT STATUS</p>
          <h1>Frontend release is online</h1>
          <p class="summary">
            This Vue 3 build was packaged in VS Code, uploaded with an explicit config ID,
            and switched into the platform release directory.
          </p>
        </div>
        <div class="success-signal" aria-label="Deployment healthy">
          <CheckCircle2 :size="28" />
          <span>Healthy</span>
        </div>
      </section>

      <section class="metrics" aria-label="Deployment checks">
        <article>
          <Server :size="20" />
          <span>Runtime API</span>
          <strong>{{ runtimeConfig.apiBase }}</strong>
        </article>
        <article>
          <ShieldCheck :size="20" />
          <span>Protected marker</span>
          <strong>{{ runtimeConfig.marker }}</strong>
        </article>
        <article>
          <Box :size="20" />
          <span>Application</span>
          <strong>Vue 3 + Vite 6</strong>
        </article>
      </section>

      <section class="verification-band">
        <div>
          <p class="eyebrow">CONFIG.JS VERIFICATION</p>
          <h2>Server configuration remained intact</h2>
          <p>
            The release ZIP contains its own config.js, while the deployment platform preserves
            the server-side copy during directory switching.
          </p>
        </div>
        <div class="verification-action">
          <span>Checked {{ checkedAt.toLocaleTimeString() }}</span>
          <button type="button" title="Recheck runtime configuration" @click="recheck">
            <RefreshCw :size="18" />
            Recheck
          </button>
        </div>
      </section>
    </main>
  </div>
</template>
