<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch } from "vue";
import { init, use, type ECharts } from "echarts/core";
import { LineChart } from "echarts/charts";
import {
  GridComponent,
  TooltipComponent,
  LegendComponent,
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
use([
  LineChart,
  GridComponent,
  TooltipComponent,
  LegendComponent,
  CanvasRenderer,
]);
const props = defineProps<{
  times: number[];
  series: { name: string; color: string; values: (number | null)[] }[];
  unit?: string;
  showSinglePoint?: boolean;
}>();
const target = ref<HTMLDivElement>();
let chart: ECharts | undefined;
let observer: ResizeObserver;
function render() {
  chart?.setOption(
    {
      animation: false,
      color: props.series.map((s) => s.color),
      grid: { top: 34, right: 18, left: 58, bottom: 32 },
      tooltip: {
        trigger: "axis",
        valueFormatter: (value: number) =>
          Number.isFinite(value)
            ? `${value.toFixed(2)} ${props.unit ?? "KB/s"}`
            : "—",
      },
      legend: {
        right: 12,
        top: 0,
        icon: "circle",
        itemWidth: 7,
        textStyle: { color: "#627087", fontSize: 12 },
      },
      xAxis: {
        type: "category",
        boundaryGap: false,
        data: props.times.map((time) =>
          new Date(time).toLocaleTimeString("zh-CN", { hour12: false }),
        ),
        axisLine: { lineStyle: { color: "#e5eaf2" } },
        axisTick: { show: false },
        axisLabel: { color: "#627087", showMaxLabel: true, hideOverlap: true },
      },
      yAxis: {
        type: "value",
        min: 0,
        name: props.unit ?? "KB/s",
        nameTextStyle: { color: "#627087" },
        splitNumber: 4,
        axisLabel: { color: "#627087" },
        splitLine: { lineStyle: { color: "#edf0f5", type: "dashed" } },
      },
      series: props.series.map((s) => ({
        name: s.name,
        type: "line",
        showSymbol:
          props.showSinglePoint === true &&
          s.values.filter((value) => value != null).length === 1,
        smooth: 0.2,
        connectNulls: false,
        lineStyle: { width: 2 },
        areaStyle: { opacity: 0.08 },
        data: s.values,
      })),
    },
    true,
  );
}
onMounted(() => {
  chart = init(target.value!);
  observer = new ResizeObserver(() => chart?.resize());
  observer.observe(target.value!);
  render();
});
watch(() => [props.times, props.series, props.unit], render, { deep: true });
onBeforeUnmount(() => {
  observer?.disconnect();
  chart?.dispose();
});
</script>
<template>
  <div
    ref="target"
    class="trend-chart"
    role="img"
    :aria-label="series.map((s) => s.name).join('、') + '实时趋势图'"
  ></div>
</template>
