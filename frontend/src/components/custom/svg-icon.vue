<script setup lang="ts">
import { computed, useAttrs } from 'vue';
import ColumnWidth from '~icons/ant-design/column-width-outlined';
import Close from '~icons/ant-design/close-outlined';
import Line from '~icons/ant-design/line-outlined';
import Language from '~icons/heroicons/language';
import FoldLeft from '~icons/line-md/menu-fold-left';
import FoldRight from '~icons/line-md/menu-fold-right';
import Swatches from '~icons/majesticons/color-swatch-line';
import ThemeAuto from '~icons/material-symbols/hdr-auto';
import ThemeDark from '~icons/material-symbols/nightlight-rounded';
import ThemeLight from '~icons/material-symbols/sunny';
import AlignLeft from '~icons/mdi/format-horizontal-align-left';
import AlignRight from '~icons/mdi/format-horizontal-align-right';
import CartOutline from '~icons/mdi/cart-outline';
import ClipboardCheck from '~icons/mdi/clipboard-check-outline';
import ClipboardText from '~icons/mdi/clipboard-text-outline';
import Domain from '~icons/mdi/domain';
import FileDocument from '~icons/mdi/file-document-outline';
import Help from '~icons/mdi/help-circle';
import Menu from '~icons/mdi/menu';
import ClipboardList from '~icons/mdi/clipboard-list-outline';
import Monitor from '~icons/mdi/monitor-dashboard';
import PinOffOutline from '~icons/mdi/pin-off-outline';
import PinOff from '~icons/mdi/pin-off';
import PinOutline from '~icons/mdi/pin-outline';
import Pin from '~icons/mdi/pin';
import TruckDelivery from '~icons/mdi/truck-delivery-outline';
import CollapseLeft from '~icons/ph/caret-double-left-bold';
import CollapseRight from '~icons/ph/caret-double-right-bold';
import SignOut from '~icons/ph/sign-out';
import UserCircle from '~icons/ph/user-circle';

defineOptions({ name: 'SvgIcon', inheritAttrs: false });

/**
 * Props
 *
 * - Support iconify and local svg icon
 * - If icon and localIcon are passed at the same time, localIcon will be rendered first
 */
interface Props {
  /** Iconify icon name */
  icon?: string;
  /** Local svg icon name */
  localIcon?: string;
}

const props = defineProps<Props>();

const attrs = useAttrs();

const bundledIcons = {
  'ant-design:column-width-outlined': ColumnWidth,
  'ant-design:close-outlined': Close,
  'ant-design:line-outlined': Line,
  'heroicons:language': Language,
  'line-md:menu-fold-left': FoldLeft,
  'line-md:menu-fold-right': FoldRight,
  'majesticons:color-swatch-line': Swatches,
  'material-symbols:hdr-auto': ThemeAuto,
  'material-symbols:nightlight-rounded': ThemeDark,
  'material-symbols:sunny': ThemeLight,
  'mdi:cart-outline': CartOutline,
  'mdi:clipboard-check-outline': ClipboardCheck,
  'mdi:clipboard-text-outline': ClipboardText,
  'mdi:domain': Domain,
  'mdi:file-document-outline': FileDocument,
  'mdi:format-horizontal-align-left': AlignLeft,
  'mdi:format-horizontal-align-right': AlignRight,
  'mdi:help-circle': Help,
  'mdi:menu': Menu,
  'mdi:monitor-dashboard': Monitor,
  'mdi:clipboard-list-outline': ClipboardList,
  'mdi:pin-off-outline': PinOffOutline,
  'mdi:pin-off': PinOff,
  'mdi:pin-outline': PinOutline,
  'mdi:pin': Pin,
  'mdi:truck-delivery-outline': TruckDelivery,
  'ph:caret-double-left-bold': CollapseLeft,
  'ph:caret-double-right-bold': CollapseRight,
  'ph:sign-out': SignOut,
  'ph:user-circle': UserCircle
};

const bundledIcon = computed(() => {
  if (props.localIcon || !props.icon) return undefined;
  const name = props.icon.replace(/^(mdi|ph)-/, '$1:');
  return Object.hasOwn(bundledIcons, name) ? bundledIcons[name as keyof typeof bundledIcons] : undefined;
});

const bindAttrs = computed<{ class: string; style: string }>(() => ({
  class: (attrs.class as string) || '',
  style: (attrs.style as string) || ''
}));

const symbolId = computed(() => {
  const { VITE_ICON_LOCAL_PREFIX: prefix } = import.meta.env;

  const defaultLocalIcon = 'no-icon';

  const icon = props.localIcon || defaultLocalIcon;

  return `#${prefix}-${icon}`;
});

</script>

<template>
  <component :is="bundledIcon" v-if="bundledIcon" aria-hidden="true" v-bind="bindAttrs" />
  <svg v-else aria-hidden="true" width="1em" height="1em" v-bind="bindAttrs">
    <use :xlink:href="symbolId" fill="currentColor" />
  </svg>
</template>

<style scoped></style>
