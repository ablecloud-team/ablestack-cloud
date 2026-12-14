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

export function formatAllocatedMemory (memoryMb) {
  if (typeof memoryMb !== 'number' && typeof memoryMb !== 'string') return '\u2014'
  if (typeof memoryMb === 'string' && !memoryMb.trim()) return '\u2014'
  const mb = Number(memoryMb)
  if (!Number.isFinite(mb) || mb < 0) return '\u2014'
  const gb = mb / 1024
  const useTb = gb >= 1024
  const value = useTb ? gb / 1024 : gb
  return `${Number(value.toFixed(3))} ${useTb ? 'TB' : 'GB'}`
}

export const TIME_UNITS = {
  millisecond: 1,
  second: 1000,
  minute: 60 * 1000,
  hour: 60 * 60 * 1000,
  day: 24 * 60 * 60 * 1000,
  week: 7 * 24 * 60 * 60 * 1000,
  month: 30 * 24 * 60 * 60 * 1000,
  quarter: 91 * 24 * 60 * 60 * 1000,
  year: 365 * 24 * 60 * 60 * 1000
}
