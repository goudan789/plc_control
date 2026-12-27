<script setup lang="ts">
import { $t } from '@/locales';

defineOptions({
  name: 'GlobalLogo'
});

interface Props {
  /** Whether to show the title */
  showTitle?: boolean;
}

withDefaults(defineProps<Props>(), {
  showTitle: true
});
</script>

<template>
  <RouterLink to="/" class="w-full flex-center gap-8px px-8px">
    <SystemLogo class="size-32px shrink-0" />
    <h2 v-show="showTitle" class="min-w-0 text-14px text-primary font-bold leading-tight">
      {{ $t('system.title') }}
    </h2>
  </RouterLink>
</template>

<style scoped></style>
