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
      if (Date.now() - this.info.at > 300000 && ['files', 'block', 'checking', 'protocol'].includes(this.info.stage)) return 'unknown'
      return this.info.stage
    }
  },
  watch: { 'resource.id': { immediate: true, handler () { this.read() } } },
  mounted () {
    window.addEventListener('sharedfs-setup', this.read)
    window.addEventListener('storage', this.read)
  },
  beforeUnmount () {
    window.removeEventListener('sharedfs-setup', this.read)
    window.removeEventListener('storage', this.read)
  },
  methods: {
    read (event) {
      const key = 'sharedfs.setup.' + this.resource.id
      if (event?.key && event.key !== key) return
      try {
        const info = JSON.parse(localStorage.getItem(key))
        this.info = info?.at && Date.now() - info.at < 86400000 ? info : null
        if (info && !this.info) localStorage.removeItem(key)
      } catch (_) { this.info = null }
    }
  }
}
</script>
<style scoped>
.setup-status { line-height: 1.5; white-space: normal; overflow-wrap: anywhere; color: var(--ui-text-secondary); }
</style>
