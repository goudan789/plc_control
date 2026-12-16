<script setup lang="ts">
import { computed } from 'vue';
import { getPaletteColorByNumber, mixColor } from '@sa/color';
import { useThemeStore } from '@/store/modules/theme';
import PwdLogin from './modules/pwd-login.vue';

const theme = useThemeStore();
const waveColor = computed(() => theme.darkMode ? getPaletteColorByNumber(theme.themeColor, 600) : theme.themeColor);
const background = computed(() => mixColor('#ffffff', theme.themeColor, theme.darkMode ? 0.5 : 0.2));
</script>

<template>
  <main class="relative min-h-full flex-center overflow-hidden px-16px py-24px" :style="{ backgroundColor: background }">
    <WaveBg :theme-color="waveColor" />
    <NCard :bordered="false" class="relative z-4 max-w-450px rd-12px">
      <header class="flex-y-center justify-between gap-16px">
        <SystemLogo class="size-48px shrink-0" />
        <h1 class="text-26px font-600 lt-sm:text-21px">车间运维</h1>
        <ThemeSchemaSwitch
          :theme-schema="theme.themeScheme"
          :show-tooltip="false"
          class="text-20px"
          @switch="theme.toggleThemeScheme"
        />
      </header>
      <h2 class="mb-16px mt-24px text-18px text-primary font-500">登录工控机监测</h2>
      <PwdLogin />
    </NCard>
  </main>
</template>
