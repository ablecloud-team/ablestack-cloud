/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package com.cloud.hypervisor.kvm.storage;

import com.cloud.hypervisor.kvm.resource.KvmVmOperationGuard;
import com.cloud.hypervisor.kvm.resource.KvmBoundedStats;

import com.cloud.exception.InternalErrorException;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.resource.LibvirtDomainXMLParser;
import com.cloud.hypervisor.kvm.resource.LibvirtVMDef;
import com.cloud.storage.Storage.StoragePoolType;
import com.cloud.storage.Storage;
import com.cloud.storage.template.TemplateConstants;
import com.cloud.utils.Pair;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.script.Script;
import com.cloud.vm.VmDetailConstants;
import org.apache.cloudstack.storage.to.SnapshotObjectTO;
import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.apache.cloudstack.utils.qemu.QemuImageOptions;
import org.apache.cloudstack.utils.qemu.QemuImg;
import org.apache.cloudstack.utils.qemu.QemuImg.PhysicalDiskFormat;
import org.apache.cloudstack.utils.qemu.QemuImgException;
import org.apache.cloudstack.utils.qemu.QemuImgFile;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;

import javax.naming.ConfigurationException;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RunWith(MockitoJUnitRunner.class)
public class KVMStorageProcessorTest {

    @Mock
    KVMStoragePoolManager storagePoolManager;

    LibvirtComputingResource resource = Mockito.mock(LibvirtComputingResource.class);

    @InjectMocks
    private KVMStorageProcessor storageProcessor;

    @Spy
    KVMStorageProcessor storageProcessorSpy = new KVMStorageProcessor(storagePoolManager, resource);

    @Mock
    Pair<String, Set<String>> diskToSnapshotAndDisksToAvoidMock;

    @Mock
    Domain domainMock;

    @Mock
    KVMStoragePool kvmStoragePoolMock;

    @Mock
    VolumeObjectTO volumeObjectToMock;

    @Mock
    SnapshotObjectTO snapshotObjectToMock;

    @Mock
    Connect connectMock;

    @Mock
    QemuImg qemuImgMock;

    @Mock
    LibvirtDomainXMLParser libvirtDomainXMLParserMock;
    @Mock
    LibvirtVMDef.DiskDef diskDefMock;

    @Mock
    Logger loggerMock;


    private static final String directDownloadTemporaryPath = "/var/lib/libvirt/images/dd";
    private static final long templateSize = 80000L;

    private AutoCloseable closeable;

    // These tests retain the existing libvirt fixtures; OS locking and bounded CLI
    // transport are exercised separately by KvmVmOperationGuardTest/KvmBoundedStatsTest.
    private org.mockito.MockedStatic<KvmVmOperationGuard> operationGuard;
    private org.mockito.MockedStatic<KvmBoundedStats> boundedStats;

    @Before
    public void mockMonitoringTransport() throws Exception {
        operationGuard = org.mockito.Mockito.mockStatic(KvmVmOperationGuard.class);
        operationGuard.when(() -> KvmVmOperationGuard.begin(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(org.mockito.Mockito.mock(KvmVmOperationGuard.class));
        operationGuard.when(() -> KvmVmOperationGuard.collect(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> ((java.util.concurrent.Callable<?>) call.getArgument(2)).call());
        operationGuard.when(() -> KvmVmOperationGuard.guestCommand(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(call -> ((org.libvirt.Domain) call.getArgument(0)).qemuAgentCommand(call.getArgument(1), call.getArgument(2), 0));
        boundedStats = org.mockito.Mockito.mockStatic(KvmBoundedStats.class);
        boundedStats.when(() -> KvmBoundedStats.info(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> ((org.libvirt.Domain) call.getArgument(0)).getInfo());
        boundedStats.when(() -> KvmBoundedStats.block(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> ((org.libvirt.Domain) call.getArgument(0)).blockStats(call.getArgument(1)));
        boundedStats.when(() -> KvmBoundedStats.network(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> ((org.libvirt.Domain) call.getArgument(0)).interfaceStats(call.getArgument(1)));
    }

    @After
    public void closeMonitoringTransport() {
        boundedStats.close();
        operationGuard.close();
    }

    @Before
    public void setUp() throws ConfigurationException {
        closeable = MockitoAnnotations.openMocks(this);
        storageProcessor = new KVMStorageProcessor(storagePoolManager, resource);
    }

    @After
    public void tearDown() throws Exception {
        closeable.close();
    }

    @Test
    public void testIsEnoughSpaceForDownloadTemplateOnTemporaryLocationAssumeEnoughSpaceWhenNotProvided() {
        boolean result = storageProcessor.isEnoughSpaceForDownloadTemplateOnTemporaryLocation(null);
        Assert.assertTrue(result);
    }

    @Test
    public void testIsEnoughSpaceForDownloadTemplateOnTemporaryLocationNotEnoughSpace() {
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            Mockito.when(resource.getDirectDownloadTemporaryDownloadPath()).thenReturn(directDownloadTemporaryPath);
            String output = String.valueOf(templateSize - 30000L);
            Mockito.when(Script.runSimpleBashScript(Mockito.anyString())).thenReturn(output);
            boolean result = storageProcessor.isEnoughSpaceForDownloadTemplateOnTemporaryLocation(templateSize);
            Assert.assertFalse(result);
        }
    }

    @Test
    public void testIsEnoughSpaceForDownloadTemplateOnTemporaryLocationEnoughSpace() {
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            Mockito.when(resource.getDirectDownloadTemporaryDownloadPath()).thenReturn(directDownloadTemporaryPath);
            String output = String.valueOf(templateSize + 30000L);
            Mockito.when(Script.runSimpleBashScript(Mockito.anyString())).thenReturn(output);
            boolean result = storageProcessor.isEnoughSpaceForDownloadTemplateOnTemporaryLocation(templateSize);
            Assert.assertTrue(result);
        }
    }

    @Test
    public void testIsEnoughSpaceForDownloadTemplateOnTemporaryLocationNotExistingLocation() {
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            Mockito.when(resource.getDirectDownloadTemporaryDownloadPath()).thenReturn(directDownloadTemporaryPath);
            String output = String.format("df: ‘%s’: No such file or directory", directDownloadTemporaryPath);
            Mockito.when(Script.runSimpleBashScript(Mockito.anyString())).thenReturn(output);
            boolean result = storageProcessor.isEnoughSpaceForDownloadTemplateOnTemporaryLocation(templateSize);
            Assert.assertFalse(result);
        }
    }

    @Test
    public void validateGetSnapshotPathInPrimaryStorage(){
        String path = "/path/to/disk";
        String snapshotName = "snapshot";
        String expectedResult = String.format("%s%s%s%s%s", path, File.separator, TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR, File.separator, snapshotName);

        String result = storageProcessor.getSnapshotOrCheckpointPathInPrimaryStorage(path, snapshotName, false);
        Assert.assertEquals(expectedResult, result);
    }

    @Test (expected = CloudRuntimeException.class)
    public void validateValidateAvailableSizeOnPoolToTakeVolumeSnapshotAvailabeSizeLessThanMinRateThrowCloudRuntimeException(){
        KVMPhysicalDisk kvmPhysicalDiskMock = Mockito.mock(KVMPhysicalDisk.class);

        Mockito.doReturn(104l).when(kvmStoragePoolMock).getAvailable();
        Mockito.doReturn(100l).when(kvmPhysicalDiskMock).getSize();

        storageProcessor.validateAvailableSizeOnPoolToTakeVolumeSnapshot(kvmStoragePoolMock, kvmPhysicalDiskMock);
    }

    @Test
    public void validateValidateAvailableSizeOnPoolToTakeVolumeSnapshotAvailabeSizeEqualOrHigherThanMinRateDoNothing(){
        KVMPhysicalDisk kvmPhysicalDiskMock = Mockito.mock(KVMPhysicalDisk.class);

        Mockito.doReturn(105l, 106l).when(kvmStoragePoolMock).getAvailable();
        Mockito.doReturn(100l).when(kvmPhysicalDiskMock).getSize();

        storageProcessor.validateAvailableSizeOnPoolToTakeVolumeSnapshot(kvmStoragePoolMock, kvmPhysicalDiskMock);
        storageProcessor.validateAvailableSizeOnPoolToTakeVolumeSnapshot(kvmStoragePoolMock, kvmPhysicalDiskMock);
    }

    private List<LibvirtVMDef.DiskDef> createDiskDefs(int iterations, boolean duplicatePath) {
        List<LibvirtVMDef.DiskDef> disks = new ArrayList<>();

        for (int i = 1; i <= iterations; i++) {
            LibvirtVMDef.DiskDef disk = new LibvirtVMDef.DiskDef();
            disk.defFileBasedDisk(String.format("path%s", duplicatePath ? "" : i), String.format("label%s", i), LibvirtVMDef.DiskDef.DiskBus.USB, LibvirtVMDef.DiskDef.DiskFmtType.RAW);
            disks.add(disk);
        }

        return disks;
    }

    @Test (expected = CloudRuntimeException.class)
    public void validateGetDiskToSnapshotAndDisksToAvoidDuplicatePathThrowsCloudRuntimeException() throws LibvirtException{
        List<LibvirtVMDef.DiskDef> disks = createDiskDefs(2, true);

        storageProcessor.getDiskToSnapshotAndDisksToAvoid(disks, "path", domainMock);
    }

    @Test (expected = CloudRuntimeException.class)
    public void validateGetDiskToSnapshotAndDisksToAvoidPathNotFoundThrowsCloudRuntimeException() throws LibvirtException{
        List<LibvirtVMDef.DiskDef> disks = createDiskDefs(5, false);

        storageProcessor.getDiskToSnapshotAndDisksToAvoid(disks, "path6", domainMock);
    }

    @Test
    public void validateGetDiskToSnapshotAndDisksToAvoidPathFoundReturnLabels() throws LibvirtException{
        List<LibvirtVMDef.DiskDef> disks = createDiskDefs(5, false);

        String expectedLabelResult = "label2";
        long expectedDisksSizeResult = disks.size() - 1;

        Pair<String, Set<String>> result = storageProcessor.getDiskToSnapshotAndDisksToAvoid(disks, "path2", domainMock);

        Assert.assertEquals(expectedLabelResult, result.first());
        Assert.assertEquals(expectedDisksSizeResult, result.second().size());
    }

    @Test (expected = LibvirtException.class)
    public void validateTakeVolumeSnapshotFailToCreateSnapshotThrowLibvirtException() throws LibvirtException{
        Mockito.doReturn(diskToSnapshotAndDisksToAvoidMock).when(storageProcessorSpy).getDiskToSnapshotAndDisksToAvoid(Mockito.any(), Mockito.anyString(), Mockito.any());
        Mockito.doReturn(new HashSet<>()).when(diskToSnapshotAndDisksToAvoidMock).second();
        Mockito.doReturn("").when(resource).getSnapshotTemporaryPath(Mockito.anyString(), Mockito.anyString());
        Mockito.doThrow(LibvirtException.class).when(domainMock).snapshotCreateXML(Mockito.anyString(), Mockito.anyInt());

        storageProcessorSpy.takeVolumeSnapshot(new ArrayList<>(), "", "", domainMock);
    }

    @Test
    public void validateTakeVolumeSnapshotSuccessReturnDiskLabel() throws LibvirtException{
        String expectedResult = "label";

        Mockito.doReturn(diskToSnapshotAndDisksToAvoidMock).when(storageProcessorSpy).getDiskToSnapshotAndDisksToAvoid(Mockito.any(), Mockito.anyString(), Mockito.any());
        Mockito.doReturn(expectedResult).when(diskToSnapshotAndDisksToAvoidMock).first();
        Mockito.doReturn(new HashSet<>()).when(diskToSnapshotAndDisksToAvoidMock).second();
        Mockito.doReturn("").when(resource).getSnapshotTemporaryPath(Mockito.anyString(), Mockito.anyString());
        Mockito.doReturn(null).when(domainMock).snapshotCreateXML(Mockito.anyString(), Mockito.anyInt());

        String result = storageProcessorSpy.takeVolumeSnapshot(new ArrayList<>(), "", "", domainMock);

        Assert.assertEquals(expectedResult, result);
    }

    @Test
    public void convertBaseFileToSnapshotFileInPrimaryStorageDirTestFailToConvertWithQemuImgExceptionReturnErrorMessage() {
        String errorMessage = "error";
        KVMStoragePool primaryPoolMock = Mockito.mock(KVMStoragePool.class);
        KVMPhysicalDisk baseFileMock = Mockito.mock(KVMPhysicalDisk.class);
        VolumeObjectTO volumeMock = Mockito.mock(VolumeObjectTO.class);

        Mockito.when(primaryPoolMock.createFolder(Mockito.anyString())).thenReturn(true);
        try (MockedConstruction<Script> scr = Mockito.mockConstruction(Script.class, ((mock, context) -> {
            Mockito.doReturn("").when(mock).execute();
        }));
             MockedConstruction<QemuImg> qemu = Mockito.mockConstruction(QemuImg.class, ((mock, context) -> {
                     Mockito.lenient().doThrow(new QemuImgException(errorMessage)).when(mock).convert(Mockito.any(QemuImgFile.class), Mockito.any(QemuImgFile.class), Mockito.any(Map.class),
                             Mockito.any(List.class), Mockito.any(QemuImageOptions.class),Mockito.nullable(String.class), Mockito.any(Boolean.class));
             }))) {
            String test = storageProcessor.convertBaseFileToSnapshotFileInStorageDir(primaryPoolMock, baseFileMock, "/path/to/snapshot", TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR, volumeMock, 0);
            Assert.assertNotNull(test);
        }
    }

    @Test
    public void convertBaseFileToSnapshotFileInPrimaryStorageDirTestFailToConvertWithLibvirtExceptionReturnErrorMessage() {
        KVMPhysicalDisk baseFile = Mockito.mock(KVMPhysicalDisk.class);
        String snapshotPath = "snapshotPath";

        Mockito.doReturn(true).when(kvmStoragePoolMock).createFolder(Mockito.anyString());
        try (MockedConstruction<QemuImg> ignored = Mockito.mockConstructionWithAnswer(QemuImg.class, invocation -> {
            throw Mockito.mock(LibvirtException.class);
        })) {
            String result = storageProcessorSpy.convertBaseFileToSnapshotFileInStorageDir(kvmStoragePoolMock, baseFile, snapshotPath, TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR, volumeObjectToMock, 1);
            Assert.assertNotNull(result);
        }
    }

    @Test
    public void sharedMountSnapshotForcesRawSourceAndKeepsQcow2Output() throws Exception {
        assertRawSnapshot(StoragePoolType.SharedMountPoint);
    }

    @Test
    public void localAllocatedRawSnapshotPreservesSourceFormat() throws Exception {
        Mockito.when(volumeObjectToMock.getAllocation()).thenReturn(com.cloud.storage.VolumeAllocationPolicy.request("off", "raw", null));
        assertRawSnapshot(StoragePoolType.Filesystem);
    }

    private void assertRawSnapshot(StoragePoolType type) throws Exception {
        Path source = Files.createTempFile("raw-snapshot", ".raw");
        try {
            org.apache.cloudstack.storage.to.PrimaryDataStoreTO store = Mockito.mock(org.apache.cloudstack.storage.to.PrimaryDataStoreTO.class);
            Mockito.when(store.getPoolType()).thenReturn(type);
            Mockito.when(store.getUuid()).thenReturn("primary");
            Mockito.when(volumeObjectToMock.getDataStore()).thenReturn(store);
            Mockito.when(volumeObjectToMock.getFormat()).thenReturn(Storage.ImageFormat.RAW);
            KVMStoragePool primary = Mockito.mock(KVMStoragePool.class);
            Mockito.when(primary.getUuid()).thenReturn("primary");
            KVMPhysicalDisk disk = new KVMPhysicalDisk(source.toString(), "raw", primary);
            try (MockedConstruction<QemuImg> construction = Mockito.mockConstruction(QemuImg.class)) {
                Assert.assertNull(storageProcessorSpy.convertBaseFileToSnapshotFileInStorageDir(kvmStoragePoolMock, disk,
                        source + ".backup", TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR, volumeObjectToMock, 30));
                Mockito.verify(construction.constructed().get(0)).convert(
                        Mockito.argThat((QemuImgFile input) -> input.getFormat() == PhysicalDiskFormat.RAW),
                        Mockito.argThat((QemuImgFile output) -> output.getFormat() == PhysicalDiskFormat.QCOW2),
                        Mockito.anyMap(), Mockito.anyList(),
                        Mockito.argThat((QemuImageOptions opts) -> java.util.Arrays.equals(opts.toCommandFlag(),
                                new String[]{"--image-opts", "driver=raw,file.filename=" + source})), Mockito.isNull(), Mockito.eq(true));
            }
        } finally {
            Files.deleteIfExists(source);
        }
    }

    @Test
    public void convertBaseFileToSnapshotFileInPrimaryStorageDirTestConvertSuccessReturnNull() throws Exception {
        KVMPhysicalDisk baseFile = Mockito.mock(KVMPhysicalDisk.class);
        String snapshotPath = "snapshotPath";

        Mockito.doReturn(true).when(kvmStoragePoolMock).createFolder(Mockito.anyString());
        try (MockedConstruction<QemuImg> ignored = Mockito.mockConstruction(QemuImg.class, (mock, context) -> {
            Mockito.doNothing().when(mock).convert(Mockito.any(QemuImgFile.class), Mockito.any(QemuImgFile.class));
        })) {
            String result = storageProcessorSpy.convertBaseFileToSnapshotFileInStorageDir(kvmStoragePoolMock, baseFile, snapshotPath, TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR, volumeObjectToMock, 1);
            Assert.assertNull(result);
        }
    }

    @Test
    public void validateIsAvailablePoolSizeDividedByDiskSizeLesserThanMinRate(){
        Assert.assertTrue(storageProcessorSpy.isAvailablePoolSizeDividedByDiskSizeLesserThanMinRate(10499l, 10000l));
        Assert.assertFalse(storageProcessorSpy.isAvailablePoolSizeDividedByDiskSizeLesserThanMinRate(10500l, 10000l));
        Assert.assertFalse(storageProcessorSpy.isAvailablePoolSizeDividedByDiskSizeLesserThanMinRate(10501l, 10000l));
    }

    @Test
    public void validateAttachOrDetachDiskShortOverloadDelegatesToWaitDetachOverload() throws Exception {
        AttachOrDetachDiskOverloadProbe probe = new AttachOrDetachDiskOverloadProbe(storagePoolManager, resource);

        probe.attachOrDetachDisk(null, true, "vm", null, 1, "serial", null, null, null, null, null, null, null, null, null, null, null, null,
                "writeback", null, "ABLESTACK", "/dev/rbd", false, false, null, null);

        Assert.assertTrue(probe.waitDetachOverloadCalled);
        Assert.assertEquals(0L, probe.waitDetachDevice);
    }

    @Test
    public void attachFileBackedQcow2AppliesFullMetadataCacheBeforeLiveAttach() throws Exception {
        final KVMPhysicalDisk physicalDisk = Mockito.mock(KVMPhysicalDisk.class);
        final KVMStoragePool pool = Mockito.mock(KVMStoragePool.class);
        final KVMStorageProcessor processor = Mockito.spy(new KVMStorageProcessor(storagePoolManager, resource));
        final Map<String, String> controllerInfo = new java.util.HashMap<>();
        controllerInfo.put(VmDetailConstants.DATA_DISK_CONTROLLER, "virtio-blk");
        Mockito.when(physicalDisk.getPool()).thenReturn(pool);
        Mockito.when(physicalDisk.getFormat()).thenReturn(PhysicalDiskFormat.QCOW2);
        Mockito.when(physicalDisk.getPath()).thenReturn("/mnt/glue-gfs/volume.qcow2");
        Mockito.when(pool.getType()).thenReturn(StoragePoolType.SharedMountPoint);
        Mockito.when(connectMock.domainLookupByName("vm")).thenReturn(domainMock);
        Mockito.when(domainMock.getXMLDesc(0)).thenReturn("<domain/>");
        Mockito.doNothing().when(processor).attachOrDetachDevice(Mockito.eq(connectMock), Mockito.eq(true), Mockito.eq("vm"), Mockito.any(LibvirtVMDef.DiskDef.class), Mockito.eq(0L));

        try (MockedConstruction<LibvirtDomainXMLParser> ignored = Mockito.mockConstruction(
                LibvirtDomainXMLParser.class, (mock, context) -> {
                    Mockito.when(mock.parseDomainXML(Mockito.anyString())).thenReturn(true);
                    Mockito.when(mock.getDisks()).thenReturn(new ArrayList<>());
                })) {
            processor.attachOrDetachDisk(connectMock, true, "vm", physicalDisk, 1, "serial",
                    null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, false, false, null, controllerInfo);
        }

        Mockito.verify(resource).setQcow2FullMetadataCache(
                Mockito.argThat(disk -> disk.getBusType() == LibvirtVMDef.DiskDef.DiskBus.VIRTIOBLK), Mockito.eq(physicalDisk));
    }

    private static class AttachOrDetachDiskOverloadProbe extends KVMStorageProcessor {
        private boolean waitDetachOverloadCalled;
        private long waitDetachDevice;

        AttachOrDetachDiskOverloadProbe(KVMStoragePoolManager storagePoolMgr, LibvirtComputingResource resource) {
            super(storagePoolMgr, resource);
        }

        @Override
        protected synchronized void attachOrDetachDisk(final Connect conn, final boolean attach, final String vmName, final KVMPhysicalDisk attachingDisk,
                                                       final int devId, final String serial, final Long bytesReadRate, final Long bytesReadRateMax,
                                                       final Long bytesReadRateMaxLength, final Long bytesWriteRate, final Long bytesWriteRateMax,
                                                       final Long bytesWriteRateMaxLength, final Long iopsReadRate, final Long iopsReadRateMax,
                                                       final Long iopsReadRateMaxLength, final Long iopsWriteRate, final Long iopsWriteRateMax,
                                                       final Long iopsWriteRateMaxLength, final String cacheMode,
                                                       final LibvirtVMDef.DiskDef.LibvirtDiskEncryptDetails encryptDetails, final String provider,
                                                       final String krbdpath, final boolean shareable, final boolean kvdoEnable,
                                                       final long waitDetachDevice, final Map<String, String> details,
                                                       final Map<String, String> controllerInfo) {
            waitDetachOverloadCalled = true;
            this.waitDetachDevice = waitDetachDevice;
        }
    }

    @Test
    public void validateValidateCopyResultResultIsNullReturn() throws CloudRuntimeException, IOException{
        storageProcessorSpy.validateConvertResult(null, "");
    }

    @Test (expected = IOException.class)
    public void validateValidateCopyResultFailToDeleteThrowIOException() throws CloudRuntimeException, IOException{
        try (MockedStatic<Files> ignored = Mockito.mockStatic(Files.class)) {
            Mockito.when(Files.deleteIfExists(Mockito.any())).thenThrow(new IOException(""));
            storageProcessorSpy.validateConvertResult("", "");
        }
    }

    @Test (expected = CloudRuntimeException.class)
    public void validateValidateCopyResulResultNotNullThrowCloudRuntimeException() throws CloudRuntimeException, IOException{
        try (MockedStatic<Files> ignored = Mockito.mockStatic(Files.class)) {
            Mockito.when(Files.deleteIfExists(Mockito.any())).thenReturn(true);
            storageProcessorSpy.validateConvertResult("", "");
        }
    }

    @Test (expected = CloudRuntimeException.class)
    public void validateDeleteSnapshotFileErrorOnDeleteThrowsCloudRuntimeException() throws Exception {
        Mockito.doReturn("").when(snapshotObjectToMock).getPath();
        try (MockedStatic<Files> ignored = Mockito.mockStatic(Files.class)) {
            Mockito.when(Files.deleteIfExists(Mockito.any(Path.class))).thenThrow(IOException.class);

            storageProcessorSpy.deleteSnapshotFile(snapshotObjectToMock);
        }
    }

    @Test
    public void validateDeleteSnapshotFileSuccess () throws IOException {
        Mockito.doReturn("").when(snapshotObjectToMock).getPath();
        try (MockedStatic<Files> filesMockedStatic = Mockito.mockStatic(Files.class)) {
            Mockito.when(Files.deleteIfExists(Mockito.any(Path.class))).thenReturn(true);

            storageProcessorSpy.deleteSnapshotFile(snapshotObjectToMock);

            filesMockedStatic.verify(() -> Files.deleteIfExists(Mockito.any(Path.class)), Mockito.times(1));
        }
    }

    @Test
    public void checkDetachSucessTestDetachReturnTrue() throws Exception {

        List<LibvirtVMDef.DiskDef> disks = createDiskDefs(2, false);
        Mockito.when(domainMock.getXMLDesc(Mockito.anyInt())).thenReturn("test");
        try (MockedConstruction<LibvirtDomainXMLParser> ignored = Mockito.mockConstruction(
                LibvirtDomainXMLParser.class, (mock, context) -> {
                    Mockito.when(mock.parseDomainXML(Mockito.anyString())).thenReturn(true);
                    Mockito.when(mock.getDisks()).thenReturn(disks);
                })) {
            Assert.assertTrue(storageProcessorSpy.checkDetachSuccess("path", domainMock));
        }
    }

    @Test
    public void checkDetachSucessTestDetachReturnFalse() throws Exception {
        List<LibvirtVMDef.DiskDef> disks = createDiskDefs(2, true);
        Mockito.when(domainMock.getXMLDesc(Mockito.anyInt())).thenReturn("test");
        try (MockedConstruction<LibvirtDomainXMLParser> ignored = Mockito.mockConstruction(
                LibvirtDomainXMLParser.class, (mock, context) -> {
                    Mockito.when(mock.parseDomainXML(Mockito.anyString())).thenReturn(true);
                    Mockito.when(mock.getDisks()).thenReturn(disks);
                })) {

            Assert.assertFalse(storageProcessorSpy.checkDetachSuccess("path", domainMock));
        }
    }

    private void attachOrDetachDeviceTest (boolean attach, String vmName, LibvirtVMDef.DiskDef xml) throws LibvirtException, InternalErrorException {
        storageProcessorSpy.attachOrDetachDevice(connectMock, attach, vmName, xml);
    }
    private void attachOrDetachDeviceTest (boolean attach, String vmName, LibvirtVMDef.DiskDef xml, long waitDetachDevice) throws LibvirtException, InternalErrorException {
        storageProcessorSpy.attachOrDetachDevice(connectMock, attach, vmName, xml, waitDetachDevice);
    }

    @Test (expected = LibvirtException.class)
    public void attachOrDetachDeviceTestThrowLibvirtException() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName(Mockito.anyString())).thenThrow(LibvirtException.class);
        attachOrDetachDeviceTest(true, "vmName", diskDefMock);
    }

    @Test
    public void attachOrDetachDeviceTestAttachSuccess() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName("vmName")).thenReturn(domainMock);
        attachOrDetachDeviceTest(true, "vmName", diskDefMock);
        Mockito.verify(domainMock, Mockito.times(1)).attachDevice(Mockito.anyString());
    }

    @Test (expected = LibvirtException.class)
    public void attachOrDetachDeviceTestAttachThrowLibvirtException() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName("vmName")).thenReturn(domainMock);
        Mockito.when(diskDefMock.toString()).thenReturn("diskDef");
        Mockito.when(diskDefMock.getDiskPath()).thenReturn("diskDef");
        Mockito.doThrow(LibvirtException.class).when(domainMock).attachDevice(Mockito.anyString());
        attachOrDetachDeviceTest(true, "vmName", diskDefMock);
    }

    @Test (expected = LibvirtException.class)
    public void attachOrDetachDeviceTestDetachThrowLibvirtException() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName("vmName")).thenReturn(domainMock);
        Mockito.doThrow(LibvirtException.class).when(domainMock).detachDevice(Mockito.anyString());
        attachOrDetachDeviceTest(false, "vmName", diskDefMock);
    }

    @Test
    public void attachOrDetachDeviceTestDetachSuccess() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName("vmName")).thenReturn(domainMock);
        Mockito.doReturn(true).when(storageProcessorSpy).checkDetachSuccess(Mockito.anyString(), Mockito.any(Domain.class));
        Mockito.when(diskDefMock.toString()).thenReturn("diskDef");
        Mockito.when(diskDefMock.getDiskPath()).thenReturn("diskDef");
        attachOrDetachDeviceTest( false, "vmName", diskDefMock, 10000);
        Mockito.verify(domainMock, Mockito.times(1)).detachDevice(Mockito.anyString());
    }

    @Test (expected = InternalErrorException.class)
    public void attachOrDetachDeviceTestDetachThrowInternalErrorException() throws LibvirtException, InternalErrorException {
        Mockito.when(connectMock.domainLookupByName("vmName")).thenReturn(domainMock);
        Mockito.doReturn(false).when(storageProcessorSpy).checkDetachSuccess(Mockito.anyString(), Mockito.any(Domain.class));
        Mockito.when(diskDefMock.toString()).thenReturn("diskDef");
        Mockito.when(diskDefMock.getDiskPath()).thenReturn("diskDef");
        attachOrDetachDeviceTest( false, "vmName", diskDefMock);
        Mockito.verify(domainMock, Mockito.times(1)).detachDevice(Mockito.anyString());
    }

    @Test
    public void generateBackupXmlTestNoParents() {
        String result = storageProcessorSpy.generateBackupXml(null, null, "vda", "path");

        Assert.assertFalse(result.contains("<incremental>"));
    }

    @Test
    public void generateBackupXmlTestWithParents() {
        String result = storageProcessorSpy.generateBackupXml(null, new String[]{"checkpointname"}, "vda", "path");

        Assert.assertTrue(result.contains("<incremental>checkpointname</incremental>"));
    }

    @Test
    public void createFolderOnCorrectStorageTestSecondaryIsNull() {
        storageProcessorSpy.createFolderOnCorrectStorage(kvmStoragePoolMock, null, new Pair<>("t", "u"));

        Mockito.verify(kvmStoragePoolMock).createFolder("u");
    }

    @Test
    public void createFolderOnCorrectStorageTestSecondaryIsNotNull() {
        KVMStoragePool secondaryStoragePoolMock = Mockito.mock(KVMStoragePool.class);

        storageProcessorSpy.createFolderOnCorrectStorage(kvmStoragePoolMock, secondaryStoragePoolMock, new Pair<>("t", "u"));

        Mockito.verify(secondaryStoragePoolMock).createFolder("u");
    }

    @Test (expected = CloudRuntimeException.class)
    public void getDiskLabelToSnapshotTestNoDisks() throws LibvirtException {
        storageProcessorSpy.getDiskLabelToSnapshot(new ArrayList<>(), null, Mockito.mock(Domain.class));
    }

    @Test (expected = CloudRuntimeException.class)
    public void getDiskLabelToSnapshotTestDiskHasNoPath() throws LibvirtException {
        LibvirtVMDef.DiskDef diskDefMock1 = Mockito.mock(LibvirtVMDef.DiskDef.class);
        Mockito.doReturn(null).when(diskDefMock1).getDiskPath();

        storageProcessorSpy.getDiskLabelToSnapshot(List.of(diskDefMock1), "Path", Mockito.mock(Domain.class));
    }

    @Test (expected = CloudRuntimeException.class)
    public void getDiskLabelToSnapshotTestDiskPathDoesNotMatch() throws LibvirtException {
        LibvirtVMDef.DiskDef diskDefMock1 = Mockito.mock(LibvirtVMDef.DiskDef.class);
        Mockito.doReturn("test").when(diskDefMock1).getDiskPath();

        storageProcessorSpy.getDiskLabelToSnapshot(List.of(diskDefMock1), "Path", Mockito.mock(Domain.class));
    }

    @Test
    public void getDiskLabelToSnapshotTestDiskMatches() throws LibvirtException {
        LibvirtVMDef.DiskDef diskDefMock1 = Mockito.mock(LibvirtVMDef.DiskDef.class);
        Mockito.doReturn("Path").when(diskDefMock1).getDiskPath();
        Mockito.doReturn("vda").when(diskDefMock1).getDiskLabel();

        String result = storageProcessorSpy.getDiskLabelToSnapshot(List.of(diskDefMock1), "Path", Mockito.mock(Domain.class));

        Assert.assertEquals("vda", result);
    }

    @Test
    public void testParseClvmSnapshotPath_ValidPath() {
        String snapshotPath = "/dev/vg-storage/volume-uuid-123/snapshot-uuid-456";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM_NG;

        try {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "parseClvmSnapshotPath", String.class, Storage.StoragePoolType.class);
            method.setAccessible(true);
            String[] result = (String[]) method.invoke(storageProcessorSpy, snapshotPath, poolType);

            Assert.assertNotNull("Should return parsed array for valid path", result);
            Assert.assertEquals("Should return 4 elements", 4, result.length);
            Assert.assertEquals("VG name should be vg-storage", "vg-storage", result[0]);
            Assert.assertEquals("Volume UUID should be volume-uuid-123", "volume-uuid-123", result[1]);
            Assert.assertEquals("Snapshot UUID should be snapshot-uuid-456", "snapshot-uuid-456", result[2]);
            Assert.assertNotNull("MD5 hash should be computed", result[3]);
        } catch (Exception e) {
            Assert.fail("Failed to test parseClvmSnapshotPath: " + e.getMessage());
        }
    }

    @Test
    public void testParseClvmSnapshotPath_InvalidPathFormat() {
        String snapshotPath = "/dev/vg-storage/invalid";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM;

        try {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "parseClvmSnapshotPath", String.class, Storage.StoragePoolType.class);
            method.setAccessible(true);
            String[] result = (String[]) method.invoke(storageProcessorSpy, snapshotPath, poolType);

            Assert.assertNull("Should return null for invalid path format", result);
        } catch (Exception e) {
            Assert.fail("Failed to test parseClvmSnapshotPath: " + e.getMessage());
        }
    }

    @Test
    public void testDeleteClvmSnapshot_SuccessfulDeletion() {
        String snapshotPath = "/dev/vg-storage/volume-uuid/snapshot-uuid";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM_NG;

        try (MockedConstruction<Script> scriptConstruction = Mockito.mockConstruction(Script.class, (mock, context) -> {
            Mockito.when(mock.execute()).thenReturn(null);
        })) {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "deleteClvmSnapshot", String.class, Storage.StoragePoolType.class, boolean.class);
            method.setAccessible(true);
            boolean result = (boolean) method.invoke(storageProcessorSpy, snapshotPath, poolType, true);

            Assert.assertTrue("Should return true for successful deletion", result);
        } catch (Exception e) {
            Assert.fail("Failed to test deleteClvmSnapshot: " + e.getMessage());
        }
    }

    @Test
    public void testDeleteClvmSnapshot_SnapshotAlreadyDeleted() {
        String snapshotPath = "/dev/vg-storage/volume-uuid/snapshot-uuid";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM;

        try (MockedConstruction<Script> scriptConstruction = Mockito.mockConstruction(Script.class, (mock, context) -> {
            Mockito.when(mock.execute()).thenReturn("Error: snapshot does not exist");
        })) {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "deleteClvmSnapshot", String.class, Storage.StoragePoolType.class, boolean.class);
            method.setAccessible(true);
            boolean result = (boolean) method.invoke(storageProcessorSpy, snapshotPath, poolType, true);

            Assert.assertTrue("Should return true when snapshot already deleted", result);
        } catch (Exception e) {
            Assert.fail("Failed to test deleteClvmSnapshot: " + e.getMessage());
        }
    }

    @Test
    public void testDeleteClvmSnapshot_DeletionFailedWithoutCheck() {
        String snapshotPath = "/dev/vg-storage/volume-uuid/snapshot-uuid";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM_NG;

        try (MockedConstruction<Script> scriptConstruction = Mockito.mockConstruction(Script.class, (mock, context) -> {
            Mockito.when(mock.execute()).thenReturn("Error: some other error");
        })) {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "deleteClvmSnapshot", String.class, Storage.StoragePoolType.class, boolean.class);
            method.setAccessible(true);
            boolean result = (boolean) method.invoke(storageProcessorSpy, snapshotPath, poolType, false);

            Assert.assertFalse("Should return false when deletion fails", result);
        } catch (Exception e) {
            Assert.fail("Failed to test deleteClvmSnapshot: " + e.getMessage());
        }
    }

    @Test
    public void testDeleteClvmSnapshot_InvalidPath() {
        String snapshotPath = "/invalid/path";
        Storage.StoragePoolType poolType = Storage.StoragePoolType.CLVM;

        try {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "deleteClvmSnapshot", String.class, Storage.StoragePoolType.class, boolean.class);
            method.setAccessible(true);
            boolean result = (boolean) method.invoke(storageProcessorSpy, snapshotPath, poolType, true);

            Assert.assertFalse("Should return false for invalid path", result);
        } catch (Exception e) {
            Assert.fail("Failed to test deleteClvmSnapshot: " + e.getMessage());
        }
    }

    @Test
    public void testComputeMd5Hash_ValidInput() {
        String input = "snapshot-uuid-123";

        try {
            Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "computeMd5Hash", String.class);
            method.setAccessible(true);
            String result = (String) method.invoke(storageProcessorSpy, input);

            Assert.assertNotNull("Should return non-null hash", result);
            Assert.assertEquals("Hash should be 32 characters long (MD5)", 32, result.length());
            Assert.assertTrue("Hash should contain only hex characters", result.matches("[0-9a-f]+"));
        } catch (Exception e) {
            Assert.fail("Failed to test computeMd5Hash: " + e.getMessage());
        }
    }

    @Test
    public void testComputeMd5Hash_EmptyInput() {
        String input = "";

        try {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "computeMd5Hash", String.class);
            method.setAccessible(true);
            String result = (String) method.invoke(storageProcessorSpy, input);

            Assert.assertNotNull("Should return non-null hash even for empty input", result);
            Assert.assertEquals("Hash should be 32 characters long (MD5)", 32, result.length());
        } catch (Exception e) {
            Assert.fail("Failed to test computeMd5Hash: " + e.getMessage());
        }
    }

    @Test
    public void testComputeMd5Hash_ConsistentResults() {
        String input = "snapshot-uuid-456";

        try {
            java.lang.reflect.Method method = KVMStorageProcessor.class.getDeclaredMethod(
                    "computeMd5Hash", String.class);
            method.setAccessible(true);
            String result1 = (String) method.invoke(storageProcessorSpy, input);
            String result2 = (String) method.invoke(storageProcessorSpy, input);

            Assert.assertEquals("Same input should produce same hash", result1, result2);
        } catch (Exception e) {
            Assert.fail("Failed to test computeMd5Hash: " + e.getMessage());
        }
    }
}
