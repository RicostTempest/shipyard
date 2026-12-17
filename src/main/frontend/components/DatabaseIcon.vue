<!-- @author xiesong @date 2026-11-18 @description 统一渲染 DBX 数据库类型图标 -->
<script setup lang="ts">
import { Database } from "@lucide/vue";
import { computed } from "vue";
const baseUrl = import.meta.env.BASE_URL;
const props = withDefaults(defineProps<{ type?: string; size?: number }>(), {
  size: 20,
});
const name = computed(
  () =>
    ({ MYSQL: "mysql", POSTGRESQL: "postgres", ORACLE: "oracle" })[
      props.type || ""
    ],
);
</script>
<template>
  <img
    v-if="name"
    :src="`${baseUrl}icons/database/${name}.svg`"
    :width="size"
    :height="size"
    class="database-type-icon"
    alt=""
    aria-hidden="true"
  />
  <Database v-else :size="size" aria-hidden="true" />
</template>
