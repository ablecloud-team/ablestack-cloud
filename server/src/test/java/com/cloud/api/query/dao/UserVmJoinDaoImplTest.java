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
package com.cloud.api.query.dao;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.MockitoAnnotations.openMocks;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;

import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VolumeDao;
import org.apache.cloudstack.annotation.dao.AnnotationDao;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.ResponseObject;
import org.apache.cloudstack.api.response.UserVmResponse;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.extension.ExtensionHelper;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.cloud.api.query.vo.UserVmJoinVO;
import com.cloud.ftctl.FtctlLifecyclePolicy;
import com.cloud.storage.Storage;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.VnfTemplateDetailVO;
import com.cloud.storage.VnfTemplateNicVO;
import com.cloud.storage.dao.VnfTemplateDetailsDao;
import com.cloud.storage.dao.VnfTemplateNicDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.UserStatisticsVO;
import com.cloud.user.UserData;
import com.cloud.user.UserDataVO;
import com.cloud.user.dao.UserDao;
import com.cloud.user.dao.UserDataDao;
import com.cloud.user.dao.UserStatisticsDao;
import com.cloud.host.dao.HostDetailsDao;
import com.cloud.utils.db.SearchBuilder;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import com.cloud.vm.dao.VbmcDao;
import com.cloud.vm.dao.VmIsoMapDao;

@RunWith(MockitoJUnitRunner.class)
public class UserVmJoinDaoImplTest extends GenericDaoBaseWithTagInformationBaseTest<UserVmJoinVO, UserVmResponse> {

    @Mock
    private org.apache.cloudstack.backup.BackupSnapshotGuard backupSnapshotGuard;
    @InjectMocks
    private UserVmJoinDaoImpl _userVmJoinDaoImpl;

    @Mock
    private UserDao userDao;

    @Mock
    private AnnotationDao annotationDao;

    @Mock
    private AccountManager accountMgr;

    @Mock
    private VMInstanceDetailsDao _vmInstanceDetailsDao;

    @Mock
    private UserStatisticsDao userStatsDao;

    @Mock
    private VnfTemplateNicDao vnfTemplateNicDao;

    @Mock
    private VnfTemplateDetailsDao vnfTemplateDetailsDao;

    @Mock
    private VMTemplateDao vmTemplateDao;
    @Mock
    private UserDataDao userDataDao;
    @Mock
    private FtctlLifecyclePolicy ftctlLifecyclePolicy;
    @Mock
    private VolumeDao _volsDao;
    @Mock
    private ExtensionHelper extensionHelper;
    @Mock
    private VbmcDao vbmcDao;
    @Mock
    private BackupDao backupDao;

    @Mock
    private org.apache.cloudstack.backup.BackupVolumeGuard backupVolumeGuard;

    @Mock
    private VmIsoMapDao vmIsoMapDao;
    @Mock
    private HostDetailsDao hostDetailsDao;

    private UserVmJoinVO userVm = new UserVmJoinVO();
    private UserVmResponse userVmResponse = new UserVmResponse();

    @Mock
    Account caller;

    @Mock
    UserVmJoinVO userVmMock;

    private Long vmId = 100L;

    private Long templateId = 101L;
    private AutoCloseable closeable;

    @Before
    public void setup() {
        closeable = openMocks(this);
        Mockito.lenient().when(vmIsoMapDao.listByVmId(anyLong())).thenReturn(Collections.emptyList());
        prepareSetup();
    }

    @Override
    @After
    public void tearDown() throws Exception {
        closeable.close();
        super.tearDown();
    }

    @Test
    public void testUpdateUserVmTagInfo(){
        testUpdateTagInformation(_userVmJoinDaoImpl, userVm, userVmResponse);
    }

    private void prepareNewUserVmResponseForVnfAppliance() {
        Mockito.when(userVmMock.getId()).thenReturn(vmId);
        Mockito.when(userVmMock.getTemplateId()).thenReturn(templateId);
        Mockito.when(userVmMock.getTemplateType()).thenReturn(Storage.TemplateType.VNF);
        Mockito.when(userVmMock.getTemplateFormat()).thenReturn(Storage.ImageFormat.OVA);

        Mockito.when(caller.getId()).thenReturn(2L);
        Mockito.when(accountMgr.isRootAdmin(nullable(Long.class))).thenReturn(true);

        SearchBuilder<UserStatisticsVO> searchBuilderMock = Mockito.mock(SearchBuilder.class);
        Mockito.doReturn(searchBuilderMock).when(userStatsDao).createSearchBuilder();
        UserStatisticsVO userStatisticsVOMock = Mockito.mock(UserStatisticsVO.class);
        Mockito.when(searchBuilderMock.entity()).thenReturn(userStatisticsVOMock);
        SearchCriteria<UserStatisticsVO> searchCriteriaMock = Mockito.mock(SearchCriteria.class);
        Mockito.doReturn(searchCriteriaMock).when(searchBuilderMock).create();
        Mockito.doReturn(Arrays.asList()).when(userStatsDao).search(searchCriteriaMock, null);
        Mockito.doReturn(Arrays.asList()).when(_volsDao).findUsableVolumesForInstance(vmId);
        Mockito.doReturn(Arrays.asList()).when(extensionHelper).getExtensionReservedResourceDetails(Mockito.anyLong());
        Mockito.doReturn(Collections.emptyList()).when(vbmcDao).listByVmId(vmId);
        Mockito.doReturn(Collections.emptyList()).when(backupDao).listByVmId(null, vmId);

        VnfTemplateNicVO vnfNic1 = new VnfTemplateNicVO(templateId, 0L, "eth0", true, true, "first");
        VnfTemplateNicVO vnfNic2 = new VnfTemplateNicVO(templateId, 1L, "eth1", true, true, "second");
        Mockito.doReturn(Arrays.asList(vnfNic1, vnfNic2)).when(vnfTemplateNicDao).listByTemplateId(templateId);

        VnfTemplateDetailVO detail1 = new VnfTemplateDetailVO(templateId, "name1", "value1", true);
        VnfTemplateDetailVO detail2 = new VnfTemplateDetailVO(templateId, "name2", "value2", true);
        VnfTemplateDetailVO detail3 = new VnfTemplateDetailVO(templateId, "name3", "value3", true);
        Mockito.doReturn(Arrays.asList(detail1, detail2, detail3)).when(vnfTemplateDetailsDao).listDetails(templateId);
    }

    @Test
    public void testNewUserVmResponseForVnfAppliance() {
        prepareNewUserVmResponseForVnfAppliance();

        UserVmResponse response = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.all), null, null, caller);

        Assert.assertEquals(2, response.getVnfNics().size());
        Assert.assertEquals(3, response.getVnfDetails().size());
    }

    @Test
    public void explicitUserDataReadIncludesVariablesWithoutLibraryId() {
        prepareNewUserVmResponseForVnfAppliance();
        Mockito.when(userVmMock.getUserDataDetails()).thenReturn("{VAR1=한글, value=1}");
        UserVmResponse response = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.all), null, true, caller);
        Assert.assertEquals("{VAR1=한글, value=1}", response.getUserDataDetails());
    }

    @Test
    public void storedUserDataCanReadPolicyOfAnAttachedTemplateWithoutReturningLibraryContent() {
        VMTemplateVO template = Mockito.mock(VMTemplateVO.class);
        UserDataVO library = Mockito.mock(UserDataVO.class);
        Mockito.when(userVmMock.getTemplateId()).thenReturn(templateId);
        Mockito.when(vmTemplateDao.findByIdIncludingRemoved(templateId)).thenReturn(template);
        Mockito.when(template.getName()).thenReturn("import placeholder");
        Mockito.when(template.getUserDataId()).thenReturn(73L);
        Mockito.when(template.getUserDataOverridePolicy()).thenReturn(UserData.UserDataOverridePolicy.APPEND);
        Mockito.when(userDataDao.findById(73L)).thenReturn(library);
        Mockito.when(library.getId()).thenReturn(73L);
        Mockito.when(library.getParams()).thenReturn("T");
        Mockito.when(library.getUserData()).thenReturn("template content");
        Mockito.when(userVmMock.getUserData()).thenReturn("template content");

        Assert.assertEquals(Map.of("status", "AVAILABLE", "name", "import placeholder", "linked", "true",
                "userdataparams", "T", "userdatapolicy", "APPEND", "matchesdefault", "true", "matchesreference", "false"),
                _userVmJoinDaoImpl.getUserDataTemplate(userVmMock));
    }

    @Test
    public void ordinaryReadDoesNotExposeTemplateOnlyVariables() {
        prepareNewUserVmResponseForVnfAppliance();
        UserVmResponse response = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.all), null, false, caller);
        Assert.assertNull(response.getUserDataDetails());
    }

    @Test
    public void testNewUserVmResponseForVnfApplianceVnfNics() {
        prepareNewUserVmResponseForVnfAppliance();

        UserVmResponse response = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.vnfnics), null, null, caller);

        Assert.assertEquals(2, response.getVnfNics().size());
        Assert.assertEquals(3, response.getVnfDetails().size());
    }

    @Test
    public void advertisedCdromCapReturnsDefaultWhenHostIdNull() {
        Assert.assertEquals(com.cloud.template.TemplateManager.DEFAULT_CDROM_MAX_PER_VM,
                _userVmJoinDaoImpl.advertisedCdromCap(null));
    }

    @Test
    public void advertisedCdromCapReturnsParsedValue() {
        com.cloud.host.DetailVO detail = Mockito.mock(com.cloud.host.DetailVO.class);
        Mockito.when(detail.getValue()).thenReturn("2");
        Mockito.when(hostDetailsDao.findDetail(7L, com.cloud.host.Host.HOST_CDROM_MAX_COUNT)).thenReturn(detail);
        Assert.assertEquals(2, _userVmJoinDaoImpl.advertisedCdromCap(7L));
    }

    @Test
    public void advertisedCdromCapFallsBackOnInvalidValue() {
        com.cloud.host.DetailVO detail = Mockito.mock(com.cloud.host.DetailVO.class);
        Mockito.when(detail.getValue()).thenReturn("xyz");
        Mockito.when(hostDetailsDao.findDetail(7L, com.cloud.host.Host.HOST_CDROM_MAX_COUNT)).thenReturn(detail);
        Assert.assertEquals(com.cloud.template.TemplateManager.DEFAULT_CDROM_MAX_PER_VM,
                _userVmJoinDaoImpl.advertisedCdromCap(7L));
    }

    @Test
    public void effectiveCdromMaxCountClampsToHypervisorCap() {
        UserVmJoinVO userVm = Mockito.mock(UserVmJoinVO.class);
        Mockito.when(userVm.getHostId()).thenReturn(7L);
        Mockito.when(userVm.getClusterId()).thenReturn(5L);
        com.cloud.host.DetailVO detail = Mockito.mock(com.cloud.host.DetailVO.class);
        int configuredCap = Integer.parseInt(com.cloud.template.TemplateManager.VmIsoMaxCount.defaultValue());
        Mockito.when(detail.getValue()).thenReturn(Integer.toString(configuredCap + 1));
        Mockito.when(hostDetailsDao.findDetail(7L, com.cloud.host.Host.HOST_CDROM_MAX_COUNT)).thenReturn(detail);
        // Use the current upstream default, then exercise a stricter host limit.
        Assert.assertEquals(configuredCap, _userVmJoinDaoImpl.effectiveCdromMaxCount(userVm));
        Mockito.when(detail.getValue()).thenReturn("1");
        Assert.assertEquals(1, _userVmJoinDaoImpl.effectiveCdromMaxCount(userVm));
    }
    @Test
    public void sourceInternalProfileIsNotAdvertisedAsOriginalTemplate() {
        Mockito.when(userVmMock.getTemplateName()).thenReturn(com.cloud.vm.VirtualMachineManager.KVM_BLANK_VM_TEMPLATE_NAME);
        Mockito.when(userVmMock.getId()).thenReturn(vmId);
        Mockito.when(_vmInstanceDetailsDao.findDetail(vmId, "vm.creation.source")).thenReturn(
                new com.cloud.vm.VMInstanceDetailVO(vmId, "vm.creation.source", "true", false));
        Assert.assertTrue(_userVmJoinDaoImpl.isInternalCreationProfile(userVmMock));
    }

    @Test
    public void ordinaryBlankInstanceRetainsItsTemplateResponse() {
        Mockito.when(userVmMock.getTemplateName()).thenReturn(com.cloud.vm.VirtualMachineManager.KVM_BLANK_VM_TEMPLATE_NAME);
        Assert.assertFalse(_userVmJoinDaoImpl.isInternalCreationProfile(userVmMock));
    }

    @Test
    public void recordedSourceTemplateRemainsVisible() {
        Mockito.when(userVmMock.getTemplateName()).thenReturn("original-admin-image");
        Assert.assertFalse(_userVmJoinDaoImpl.isInternalCreationProfile(userVmMock));
        Mockito.verifyNoInteractions(_vmInstanceDetailsDao);
    }

    @Test
    public void sourceFirmwareIsReturnedEvenWhenNonFirmwareDetailsExist() {
        prepareNewUserVmResponseForVnfAppliance();
        com.cloud.vm.VMInstanceDetailVO source = new com.cloud.vm.VMInstanceDetailVO(vmId, "vm.creation.source", "true", true);
        Mockito.when(_vmInstanceDetailsDao.listDetails(vmId, true)).thenReturn(Collections.singletonList(source));
        UserVmResponse bios = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.all), null, null, caller);
        Assert.assertEquals("Bios", bios.getBootType());
        Assert.assertEquals("legacy", bios.getBootMode());
        Mockito.when(_vmInstanceDetailsDao.listDetails(vmId, true)).thenReturn(Arrays.asList(source,
                new com.cloud.vm.VMInstanceDetailVO(vmId, "UEFI", "LEGACY", true)));
        UserVmResponse uefi = _userVmJoinDaoImpl.newUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVmMock,
                EnumSet.of(ApiConstants.VMDetails.all), null, null, caller);
        Assert.assertEquals("Uefi", uefi.getBootType());
        Assert.assertEquals("legacy", uefi.getBootMode());
    }

}
