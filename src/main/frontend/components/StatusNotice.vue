<script setup lang="ts">
import {
  CircleCheck,
  CircleAlert,
  TriangleAlert,
  Info,
  LoaderCircle,
} from "@lucide/vue";
withDefaults(
  defineProps<{
    variant?: "success" | "error" | "warning" | "info" | "pending";
    title?: string;
    message?: string;
  }>(),
  { variant: "info", title: "", message: "" },
);
</script>
<template>
  <div
    class="alert status-notice"
    :class="variant"
    :role="variant === 'error' ? 'alert' : 'status'"
    :aria-live="
      variant === 'error' ? 'assertive' : variant === 'info' ? 'off' : 'polite'
    "
    aria-atomic="true"
  >
    <CircleCheck v-if="variant === 'success'" :size="18" aria-hidden="true" />
    <CircleAlert
      v-else-if="variant === 'error'"
      :size="18"
      aria-hidden="true"
    />
    <TriangleAlert
      v-else-if="variant === 'warning'"
      :size="18"
      aria-hidden="true"
    />
    <LoaderCircle
      v-else-if="variant === 'pending'"
      :size="18"
      aria-hidden="true"
      class="spinning"
    />
    <Info v-else :size="18" aria-hidden="true" />
    <div class="status-notice-content">
      <div class="status-notice-message">
        <strong v-if="title">{{ title }}</strong>
        <span v-if="message || $slots.default"
          ><slot>{{ message }}</slot></span
        >
      </div>
      <div v-if="$slots.detail" class="status-notice-detail">
        <slot name="detail" />
      </div>
    </div>
    <div v-if="$slots.actions" class="status-notice-actions">
      <slot name="actions" />
    </div>
  </div>
</template>
