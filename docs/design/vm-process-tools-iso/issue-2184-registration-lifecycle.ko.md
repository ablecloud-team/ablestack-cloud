<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
 -->

# ABLESTACK Tools ISO 등록·교체 및 게스트 설치 검증 설계

[이슈 #2184](https://github.com/ablecloud-team/ablestack-cloud/issues/2184)

## 문제와 확인 결과

31번 클러스터의 `R10-Sparse-Clone4`(Rocky Linux 10.2)에서 프로세스 탭의 **ABLESTACK Tools 설치**를 열면 등록 정보 오류가 표시된다. Mold API의 `getVirtualMachineProcessCapabilities`도 `toolsiso.status=INVALID_CONFIG`를 반환했다. 이 VM은 `RPC_DISABLED`였고, 같은 계열의 이미 설치된 `R10-Sparse`는 프로세스 `READY`인데도 카탈로그 진단은 동일했다.

- `vm.process.tools.iso.catalog`의 UUID 4개 가운데 Rocky·Ubuntu·Debian 3개는 2026-10-28의 `ISO.DELETE` 완료 이후 삭제 상태로 남아 있었다. Windows 항목과 별도로 남아 있는 세 Linux 계열 ISO는 31번 영역에서 Ready였다. 해당 ISO 파일 4개의 SHA-512는 Mold에 저장된 체크섬과 일치했다.
- `TemplateManagerImpl#deleteIso`는 VM이 사용 중인 ISO를 보호하지만 카탈로그의 참조는 검사하지 않는다. `VmProcessToolsIsoCatalog#resolve`는 삭제된 ISO 하나를 읽으면 예외를 발생시켜 다른 영역과 OS 계열의 정상 후보도 반환하지 못한다. 카탈로그 조회는 영역 연결을 확인하고, 다운로드 완료와 접근 권한은 연결 직전 UI의 `listIsos` 검사에 의존한다.
- `VmProcessToolsDialog#loadMedia`는 최초 카탈로그가 `MATCHED`가 아니면 새 capability를 조회하기 전에 종료한다. 같은 대화상자에서 다시 조회할 때도 이전 응답에 막힐 수 있다.
- 31번의 별도 Rocky Linux 9.5 시험 VM에서 정상 Rocky ISO를 Mold의 일반 `attachIso`로 연결했다. 게스트에서 ISO를 읽기 전용으로 마운트하고 루트의 `install-linux.sh`를 실행했다. 설치가 종료 코드 0을 반환했고 QGA RPC 8개가 활성화됐다. Mold가 `READY`를 반환한 뒤 새 프로세스 스냅샷은 `OK`, 시험 VM의 정지·재기동 뒤 새 부팅 ID의 스냅샷은 `PARTIAL`이었다. 두 결과 모두 현재 프로세스 탭의 읽기 검증 기준을 충족했다. 연결 작업 `62de4b6b-daa6-4c5a-bccc-e86425648b32`, 최초와 재기동 후 조회 작업 `339362c8-bd8a-4480-bdd0-ba4f65c4fa54`, `1b8df5ba-b0f0-4718-a587-82b2c66c62c0`를 확인했다. 시험 VM 2대와 ROOT 볼륨을 정리했다.
- 관련 서버 단위 테스트 15건이 통과했다. 31번의 현재 등록 메타데이터를 그대로 넣은 코드 재현에서 Rocky 10과 Windows Server 2022 모두 `INVALID_CONFIG`였다. 삭제된 후보를 Ready 후보로 바꿔 입력한 경우 두 계열 모두 `MATCHED`였다. Rocky 10.2 대상 VM은 실제 오류와 게스트 상태를 조회했다. 31번의 설정 교체와 Rocky 10.2·Ubuntu·Debian·Windows의 신규 설치 시험은 구현 단계의 검증 대상으로 둔다.

## 설계

### 1. 산출물과 등록 정보의 수명주기

1. qemu-exec-tools의 `process-guest-isos.yml`에서 생성하는 `manifest.json`과 `SHA256SUMS`를 재사용한다. manifest의 가족별 지원 OS 버전, 아키텍처, 파일 크기, SHA-256, 소스 커밋 및 Actions 실행 ID를 읽는다. 시험용 Actions 산출물의 현재 보관기간인 14일이 지나도 다시 설치할 수 있도록, 관리자가 선택한 검증본은 지속 보관되는 제품 배포 경로에 둔다.
2. Mold 관리자는 승인된 산출물을 기존 ISO 등록·복사 흐름으로 가져온다. 등록 후 영역별 보조 스토리지에서 이미지가 Ready이고 ISO가 비부팅 매체인지, 아키텍처와 실파일 체크섬이 manifest와 일치하는지 서버에서 확인한다. 관리자 입력 등록명은 표시용으로 쓰고, 새 등록의 계열과 지원 범위는 검증된 manifest에서 가져온다. 임의 URL의 자동 다운로드를 기본 동작에 추가하지 않는다.
3. 영역·OS 계열·아키텍처별로 현재 선택하는 ISO 한 개와 이전 후보를 버전으로 기록한다. 새 ISO는 준비 완료 전까지 후보 상태로 둔다. 활성 전환은 기존 리비전을 비교한 뒤 원자적으로 기록하고, 교체 실패나 동시 변경은 기존 정상 매체에 영향을 주지 않는다. 활성 또는 명시적으로 보존한 복원용 ISO의 삭제는 관련 영역·계열·대체 절차를 제시해 막는다. 전체 삭제와 영역 단위 삭제를 모두 확인하고, 이미 VM에 연결된 ISO의 기존 보호도 적용한다.
4. 기존 UUID 배열과 객체형 설정을 읽어 이행 미리보기를 제공한다. 삭제된 UUID, 중복, 영역 미등록, 다운로드 미완료, 체크섬 불일치를 항목별로 표시한다. DB에 남아 있는 이름이 비슷한 ISO를 임의로 승격하지 않는다. 관리자가 검증된 대체 항목을 지정한 뒤 반영하고, 활성 전환과 삭제 거절 및 복원 기록을 남긴다.

### 2. 선택과 연결을 상태별로 처리

1. 카탈로그 구조 자체의 오류와 개별 ISO의 상태 오류를 구분한다. 다른 계열이나 영역의 삭제된 항목은 유효한 현재 후보를 가로막지 않는다. 해당 VM의 대상 항목이 비정상이면 `미등록`, `삭제됨`, `영역에 없음`, `다운로드 중 또는 실패`, `체크섬 불일치` 중 확인 가능한 원인을 반환한다. 대상 슬롯에 유효한 후보가 하나로 결정되지 않으면 연결을 차단한다.
2. 지원 범위는 게스트 설치 코드와 검증된 manifest에 일치시킨다. 현재 ISO의 설치 스크립트는 `rocky`를 허용하고 manifest는 Rocky만 명시한다. 기존 Cloud 매칭의 RHEL 후보는 실제 RHEL 패키지·오프라인 설치 검증이 확보될 때까지 설치 지원으로 안내하지 않는다. QGA 연결 불가 시 등록 OS를 이용한 기존 안내는 실제 OS 확인을 요구하며, 관측 OS 불일치나 미지원 아키텍처에는 적용하지 않는다.
3. 대화상자를 열거나 재조회할 때 이전 props에 의존하기 전에 최신 capability와 ISO 상태를 요청한다. 사용자에게는 설치를 진행할 수 있는지와 다음 조치를 표시하고, 권한 있는 관리자에게는 실패한 영역·계열과 ISO 식별자를 제공한다. VM, 사용자 또는 작업이 바뀐 뒤 도착하는 이전 응답은 적용하지 않는다.
4. 전용 Tools 연결 요청에서 서버가 현재 VM 권한, 영역, 카탈로그 리비전, ISO 사용 권한, 다운로드 상태와 CD 슬롯을 재검증하고 기존 `attachIso` 실행 경로를 호출한다. 이미 같은 ISO가 연결된 경우 연결 완료로 표시한다. 다른 ISO는 사용자가 선택하기 전까지 유지한다. 승인된 연결 작업의 job ID를 보존해 지연이나 대화상자 재진입 시 같은 작업을 조회한다.

### 3. 게스트 설치와 Mold 재검증

1. ISO 연결 직후에는 **게스트 설치 대기**를 표시한다. Linux는 연결한 ISO 장치를 확인해 읽기 전용으로 마운트하고 ISO 루트의 `install-linux.sh`를 실행한다. Windows는 해당 볼륨을 확인하고 관리자 권한으로 ISO 루트 `install.bat`를 실행한다. QGA가 없거나 실행 RPC가 비활성화된 경우에도 게스트 콘솔에서 진행할 수 있어야 한다.
2. 재검증은 현재 VM의 QGA 연결, 필수 RPC 8개, 어댑터 버전과 실행 결과를 읽는다. 현재 VM과 부팅 ID에 해당하는 새 프로세스 스냅샷이 `OK` 또는 `PARTIAL`일 때만 설치 완료를 표시한다. 설치 파일 실행 결과와 호스트 검증을 별도 상태로 표시하고, 재기동이 필요한 경우 동일한 흐름에서 다시 확인한다.

## UI 목업

[대화형 목업](mockup/index.html)을 내려받아 브라우저에서 열면 관리자와 VM 사용자 화면을 전환할 수 있다. 목업의 동작과 설치 결과는 예시다.

1. **관리자 · 이미지 → ISO → Tools ISO 관리.** 31번 영역에서 Rocky Linux 행의 **ISO 삭제됨** 상태를 확인한다. 기존 ISO 등록 화면으로 가져온 배포본을 교체 후보로 지정하고, Ready·SHA-256·비부팅 ISO 검증 후 **활성화**한다.
2. **VM 사용자 · 가상머신 → 프로세스 → ABLESTACK Tools 설치.** 대상 ISO가 삭제됐으면 31번 영역과 Rocky Linux 계열을 명시하고 **다시 확인**을 제공한다. 관리자가 활성화한 뒤 다시 열거나 상태를 조회하면 **ISO 연결**을 실행할 수 있다. 정상 Windows ISO는 Rocky 항목이 비정상인 동안에도 선택할 수 있다.
3. **VM 콘솔 → Mold 설치 확인.** 연결된 뒤 설치 창에는 **게스트 설치 대기**와 OS별 명령이 표시된다. Linux는 `lsblk`로 장치를 확인하고 ISO를 읽기 전용으로 마운트해 `install-linux.sh`를 실행한다. Windows는 관리자 PowerShell에서 `Get-Volume`으로 드라이브를 확인하고 `install.bat`를 실행한다. **게스트 콘솔 예시**로 명령과 출력 예를 확인할 수 있다. 설치 후 Mold의 **설치 확인**으로 QGA 연결, 필수 RPC 8개와 새 프로세스 스냅샷을 확인한다.

## 인수 조건

| 시험 | 기대 결과 |
| --- | --- |
| 삭제된 UUID 및 영역·계열 격리 | 31번과 같은 설정을 재현하고 삭제된 항목을 식별한다. 유효한 다른 계열·영역은 계속 사용할 수 있다. 잘못된 JSON·해시·아키텍처는 연결을 차단한다. |
| 가져오기·활성 전환·삭제 보호 | 후보가 Ready 및 해시 검증 상태가 된 뒤 활성화된다. 저장 실패와 동시 업데이트 시 정상 매체가 계속 선택된다. 참조 중인 ISO의 전체·영역 삭제가 차단되고 검증된 매체로 교체·복원할 수 있다. |
| Process 탭에서 ISO 연결 | 권한 있는 사용자가 선택부터 비동기 작업 완료까지 진행하고 DB와 libvirt의 실제 CD-ROM이 같은 ISO를 가리킨다. 권한 없음, 다른 ISO 연결, 작업 지연 및 실패 뒤 재조회, 대화상자 재진입을 점검한다. |
| 설치 창의 CLI 안내 | Linux는 실제 CD 장치 확인·읽기 전용 마운트·실행 명령을, Windows는 드라이브 확인·관리자 PowerShell 실행 명령을 표시한다. 필요한 명령은 QGA가 비활성일 때도 확인할 수 있다. 설치 확인 실패 시 다음 조치를 표시한다. |
| 게스트 설치와 재기동 | 31번의 격리 VM에서 Rocky 10.2 및 기존 지원 계열별 설치를 실행한다. ISO 연결 직후에는 설치 대기로 보이고, 설치 후 QGA/RPC/어댑터 및 새 스냅샷이 검증된다. 재기동 뒤 새 부팅 ID로 다시 확인한다. |
| 기존 경로 회귀 | 정상 프로세스 조회, 일반 ISO 연결·분리, #2180에서 검증한 공유 NFS의 VM 시작·라이브 마이그레이션이 계속 동작한다. |

관련 이력은 Cloud #1173, #1194와 qemu-exec-tools [#65](https://github.com/ablecloud-team/ablestack-qemu-exec-tools/issues/65), [#79](https://github.com/ablecloud-team/ablestack-qemu-exec-tools/issues/79)다.
