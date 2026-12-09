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

# 프로세스 관리 ABLESTACK Tools ISO 연결

Cloud #1173/#1194 / qemu-exec-tools #65/#79. 이 기능은 Global 설정 `vm.process.management.enabled=true`인 경우에만 이용한다.

## ISO 등록과 설정

관리자는 **이미지 → ISO**에서 승인된 qemu-exec-tools 배포본을 비부팅 x86_64 ISO로 등록하거나 복사한다. 영역별 Ready 상태를 확인하고 **Tools ISO 관리**에서 영역과 OS 계열을 선택한다. 등록된 후보 ISO, 같은 배포본의 `manifest.json`과 `SHA256SUMS`를 지정해 **후보 검증** 후 **활성화**한다. 배포본과 두 메타데이터 파일은 Actions 산출물 보관기간 이후에도 접근 가능한 배포 경로에 보관한다.

Mold는 대상 영역에 있는 Ready 파일의 크기와 SHA-256을 검증하고 배포본의 지원 OS 버전, 아키텍처, 소스 커밋 및 Actions 실행 ID를 기록한다. 관리 화면에서 활성화한 ISO의 OS 계열은 manifest에서 정한다. 기존 ISO의 연결은 유지되며, 이후 새로 요청하는 연결에는 활성 ISO를 사용한다. 보존된 이전 ISO는 검증 후 복원할 수 있다. 활성 또는 보존 중인 ISO의 삭제를 차단하며, 보존을 해제한 뒤에는 기존 VM 연결 여부를 적용한다.

기존 글로벌 설정 `vm.process.tools.iso.catalog`은 관리 화면의 이행 미리보기에서 읽는다. UUID 배열과 `isoId`를 포함하는 기존 객체 배열을 지원한다. 이행 전에는 ISO 이름에서 계열을 확인한다. 관리 화면에서 활성화한 영역·계열은 새 후보를 사용하고, 이행할 때까지 다른 슬롯은 기존 설정을 읽는다. 삭제·중복·영역 미등록과 다운로드 문제는 미리보기에 개별 표시한다.

## 매칭과 검증

QGA가 보고한 OS와 Cloud에 등록된 VM OS가 일치해야 한다. Rocky 8.x/9.x/10.x, Ubuntu 22.04/24.04/26.04, Debian 12/13, Windows 11과 Windows Server 2019/2022/2025를 대상으로 하며, 활성 배포본 manifest의 지원 범위도 충족해야 한다. RHEL 지원 범위에는 실제 RHEL 오프라인 패키지와 설치 검증이 필요하다.

Mold는 현재 영역에서 활성 후보의 존재, Ready 상태와 매체 조건을 확인한다. 이행 전 설정에서 같은 계열에 Ready 후보가 여러 개이면 `AMBIGUOUS`를 반환한다. 삭제된 항목이나 다운로드가 실패한 항목의 영향은 해당 영역·OS 계열의 선택에 적용한다. 연결 요청은 서버에서 카탈로그 리비전, ISO 사용 권한, 영역과 CD 슬롯을 다시 확인한 뒤 기존 `attachIso` 경로를 사용한다.

Cloud 등록 OS가 실제 게스트 OS와 다르면 `OS_MISMATCH`, 지원하지 않는 OS는 `UNSUPPORTED_OS`, 해당 영역의 계열 ISO가 없으면 `NO_MATCH`, UUID나 ISO 메타데이터가 잘못됐으면 `INVALID_CONFIG`를 반환한다. QGA 연결 불가로 OS 관측만 없는 경우에는 지원되는 등록 OS와 템플릿 x86_64 정보를 사용해 설치 매체를 안내할 수 있다. 이때 `selectionSource: REGISTERED_OS`와 등록 OS 이름을 반환하고, 사용자가 콘솔에서 실제 OS 일치를 확인해야 연결 버튼이 활성화된다. 이 정보는 실행 권한이나 READY를 부여하지 않는다. 실제 관측 불일치·호스트 검사 실패·알 수 없는 등록 OS·다른 아키텍처는 이 안내로 우회하지 않는다. 확인 가능한 등록 정보가 없으면 `OS_UNKNOWN`을 유지하며 일반 ISO 탭에서 관리자가 설치 매체를 확인해야 한다. 기본값 `[]`은 ISO 자동 추천만 비활성화한다.

프로세스 탭은 기존 `attachIso` 비동기 작업과 CD 슬롯 검사를 사용한다. 다른 ISO가 연결되어 있으면 자동 분리하지 않는다. ISO 연결 성공은 `게스트 설치 대기`이며 READY가 아니다. 게스트 콘솔에서 관리자 권한으로 설치하거나 복구한다. Linux는 `lsblk`로 Tools ISO에 해당하는 CD 장치를 확인하고 읽기 전용으로 마운트한 뒤 `bash /mnt/ablestack-tools/install-linux.sh`를 인수 없이 실행한다. Windows는 CD-ROM 볼륨의 드라이브 문자를 확인하고 관리자 권한의 64비트 Windows PowerShell에서 ISO 루트의 `install.bat`를 인수 없이 실행한다. 두 루트 설치 파일은 QGA/드라이버 및 프로세스 어댑터 설치를 함께 수행하며 `--mode process-management`나 `-Mode Apply`를 받지 않는다. Windows 설치 프로그램이 재시작을 요청하면 Windows를 재시작하고 같은 설치 명령을 다시 실행한 뒤 Mold에서 설치를 확인한다. 배포용 ISO는 호스트의 qemu-exec-tools 호환 카탈로그에서 승인한 게스트 어댑터를 포함해야 한다. ISO 파일 무결성은 ISO 관리 화면에서 검증하고, 어댑터 승인은 게스트 설치 확인에서 검증한다.

`READY`는 C2 실행 검증이 현재 VM에 대해 READY와 `process.list`를 반환하고 필수 QGA RPC 8개가 모두 ENABLED이며, Cloud의 읽기 작업이 같은 VM의 유효한 bootId/snapshotId와 만료 전 OK/PARTIAL snapshot을 반환한 뒤에만 표시한다. QGA 실행 RPC가 막힌 상태에서 QGA로 자기 자신을 고치려 하지 않는다. 연결·설치 성공 메시지·DB 설정만으로 READY 처리하지 않는다. 결과가 불명확한 연결 작업은 기존 job을 조회하고 재연결하지 않는다. 읽기 검증 timeout도 받은 job ID를 보존해 다음 확인에서 같은 결과를 조회한다. 대화상자를 다시 열면 ISO가 실제로 연결되어 있는지 재조회하며, VM/사용자/프로젝트 변경·닫기 후 늦은 응답은 화면에 반영하지 않는다.
