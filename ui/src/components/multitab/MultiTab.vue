// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

<!--
<template>
  <div style="margin: -23px -24px 24px -24px">
    &lt;!&ndash;<a-dropdown :trigger="['contextmenu']" overlayClassName="multi-tab-menu-wrapper">
      <a-menu slot="overlay">
        <a-menu-item key="1">1st menu item</a-menu-item>
        <a-menu-item key="2">2nd menu item</a-menu-item>
        <a-menu-item key="3">3rd menu item</a-menu-item>
      </a-menu>
    </a-dropdown>&ndash;&gt;
    <a-tabs
      hideAdd
      v-model="activeKey"
      type="editable-card"
      :tabBarStyle="{ background: '#FFF', margin: 0, paddingLeft: '16px', paddingTop: '1px' }"
      @edit="onEdit"
    >
      <a-tab-pane v-for="page in pages" :style="{ height: 0 }" :tab="page.meta.title" :key="page.fullPath" :closable="pages.length > 1">
      </a-tab-pane>
      <template slot="renderTabBar" slot-scope="props, DefaultTabBar">
        <component :is="DefaultTabBar" {...props} />
      </template>
    </a-tabs>
  </div>
</template>
-->

<script>
import MoldMenuItem from '@/components/view/MoldMenuItem'

export default {
  name: 'MultiTab',
  data () {
    return {
      fullPathList: [],
      pages: [],
      activeKey: '',
      newTabIndex: 0
    }
  },
  created () {
    this.pages.push(this.$route)
    this.fullPathList.push(this.$route.fullPath)
    this.selectedLastPath()
  },
  methods: {
    onEdit (targetKey, action) {
      this[action](targetKey)
    },
    remove (targetKey) {
      this.pages = this.pages.filter(page => page.fullPath !== targetKey)
      this.fullPathList = this.fullPathList.filter(path => path !== targetKey)
      // 判断当前标签是否关闭，若关闭则跳转到最后一个还存在的标签页
      if (!this.fullPathList.includes(this.activeKey)) {
        this.selectedLastPath()
      }
    },
    selectedLastPath () {
      this.activeKey = this.fullPathList[this.fullPathList.length - 1]
    },

    // content menu
    renderTabPaneMenu (path) {
      const index = this.fullPathList.indexOf(path)
      const lastIndex = this.fullPathList.length - 1
      const actions = [
        { key: 'current', disabled: lastIndex === 0, reason: 'keep.one', close: () => [path] },
        { key: 'right', disabled: index === lastIndex, reason: 'none.right', close: () => this.fullPathList.slice(index + 1) },
        { key: 'left', disabled: index === 0, reason: 'none.left', close: () => this.fullPathList.slice(0, index) },
        { key: 'others', disabled: lastIndex === 0, reason: 'none.others', close: () => this.fullPathList.filter(item => item !== path) }
      ]
      return (
        <a-menu selectable={false}>
          {actions.map(action => (
            <MoldMenuItem
              key={action.key}
              disabled={action.disabled}
              disabledReason={this.$t('message.navigation.tab.' + action.reason)}
              onClick={() => action.close().forEach(item => this.remove(item))}>
              {this.$t('label.navigation.tab.close.' + action.key)}
            </MoldMenuItem>
          ))}
        </a-menu>
      )
    },
    renderTabPane (title, path) {
      return (
        <a-dropdown trigger={['contextmenu']} v-slots={{ overlay: () => this.renderTabPaneMenu(path) }}>
          <span style={{ userSelect: 'none' }}>{title}</span>
        </a-dropdown>
      )
    }
  },
  watch: {
    '$route.fullPath': function (fullPath) {
      this.activeKey = fullPath
      if (this.fullPathList.indexOf(fullPath) < 0) {
        this.fullPathList.push(fullPath)
        this.pages.push(this.$route)
      }
    },
    activeKey: function (newPathKey) {
      this.$router.push({ path: newPathKey })
    }
  },
  render () {
    const { onEdit, $data: { pages } } = this
    const panes = pages.map(page => {
      return (
        <a-tab-pane
          style={{ height: 0 }}
          tab={this.renderTabPane(page.meta.title, page.fullPath)}
          key={page.fullPath} closable={pages.length > 1}
        >
        </a-tab-pane>)
    })

    return (
      <div class="multi-tab">
        <div class="multi-tab-wrapper">
          <a-tabs
            hideAdd
            type={'editable-card'}
            v-model={this.activeKey}
            tabBarStyle={{ background: '#FFF', margin: 0, paddingLeft: '16px', paddingTop: '1px' }}
            {...{ on: { edit: onEdit } }}>
            {panes}
          </a-tabs>
        </div>
      </div>
    )
  }
}
</script>

<style lang="less" scoped>
  .multi-tab {
    margin: -23px -24px 24px -24px;
    background: #fff;
  }

  .topmenu .multi-tab-wrapper {
    max-width: 1200px;
    margin: 0 auto;
  }
</style>
