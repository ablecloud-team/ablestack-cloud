<!-- Licensed under the Apache License, Version 2.0. See NOTICE. -->
<template>
  <div class="setup-status">
    <div>{{ $t('label.sharedfs.setup.' + stage) }}</div>
    <small v-if="info?.at">{{ new Date(info.at).toLocaleString() }}</small>
    <div v-if="info?.last && stage !== 'verified'">{{ $t('label.sharedfs.setup.last') }} {{ new Date(info.last).toLocaleString() }}</div>
    <div>{{ $t('label.sharedfs.setup.client') }}</div>
  </div>
</template>
<script>
export default {
  props: { resource: { type: Object, required: true } },
  data () { return { info: null } },
  computed: {
    stage () {
      if (!this.info || this.resource.state !== 'Ready') return 'unknown'
      return this.info.stage
    }
  },
  watch: { 'resource.id': { immediate: true, handler () { this.read() } } },
  mounted () { window.addEventListener('sharedfs-setup', this.read) },
  beforeUnmount () { window.removeEventListener('sharedfs-setup', this.read) },
  methods: {
    read () {
      try {
        this.info = JSON.parse(sessionStorage.getItem('sharedfs.setup.' + this.resource.id))
      } catch (_) { this.info = null }
    }
  }
}
</script>
<style scoped>
.setup-status { line-height: 1.5; white-space: normal; min-width: 10em; }
</style>
