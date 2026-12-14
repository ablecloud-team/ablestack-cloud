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
package com.cloud.baremetal.manager;

import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.cloud.configuration.Config;
import com.cloud.user.AccountManager;
import com.cloud.user.AccountVO;
import com.cloud.user.UserVO;
import com.cloud.user.dao.AccountDao;
import com.cloud.user.dao.UserDao;

@RunWith(MockitoJUnitRunner.class)
public class BaremetalVlanManagerImplTest {

    @Mock
    private AccountDao acntDao;

    @Mock
    private UserDao userDao;

    @Mock
    private AccountManager acntMgr;

    @Mock
    private ConfigurationDao configDao;

    @InjectMocks
    private BaremetalVlanManagerImpl manager;

    @Test
    public void startSkipsBaremetalSystemAccountCreationWhenNotificationDisabled() {
        Mockito.when(configDao.getValue(Config.BaremetalProvisionDoneNotificationEnabled.key())).thenReturn("false");

        Assert.assertTrue(manager.start());
        Mockito.verify(acntDao, Mockito.never()).persist(Mockito.any(AccountVO.class));
        Mockito.verify(userDao, Mockito.never()).persist(Mockito.any(UserVO.class));
        Mockito.verify(acntMgr, Mockito.never()).createApiKeyAndSecretKey(Mockito.anyLong());
    }

    @Test
    public void startSkipsBaremetalSystemAccountCreationWhenNotificationNull() {
        Mockito.when(configDao.getValue(Config.BaremetalProvisionDoneNotificationEnabled.key())).thenReturn(null);

        Assert.assertTrue(manager.start());
        Mockito.verify(acntDao, Mockito.never()).persist(Mockito.any(AccountVO.class));
        Mockito.verify(userDao, Mockito.never()).persist(Mockito.any(UserVO.class));
        Mockito.verify(acntMgr, Mockito.never()).createApiKeyAndSecretKey(Mockito.anyLong());
    }
}
