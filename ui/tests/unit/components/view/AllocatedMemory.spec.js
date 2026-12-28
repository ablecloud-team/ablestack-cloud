// Licensed to the Apache Software Foundation (ASF) under one or more
// contributor license agreements. See the NOTICE file for copyright ownership.
// Licensed under the Apache License, Version 2.0 (the "License"); you may obtain
// a copy at http://www.apache.org/licenses/LICENSE-2.0 . Distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
import ListView from '@/components/view/ListView'

jest.mock('@/store', () => ({ getters: {} }))
jest.mock('@/api', () => ({ getAPI: jest.fn() }))

test.each([
  [16384, '16 GB'],
  [8192, '8 GB'],
  [512, '0.5 GB'],
  [1048575, '1023.999 GB'],
  [1048576, '1 TB'],
  [1572864, '1.5 TB']
])('formats %s MB as %s', (memoryMb, expected) => {
  expect(ListView.methods.formatAllocatedMemory(memoryMb)).toBe(expected)
})
