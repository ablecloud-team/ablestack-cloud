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

# SharedFS와 Kubernetes 실패 자원의 UI 복구 및 완전 삭제

[개선 이슈 #2464](https://github.com/ablecloud-team/ablestack-cloud/issues/2464) · 설계 초안

## 문제와 목표

31·22번 Europa 시험 환경에서 실패한 작업이 다음 작업을 계속 차단했다. 운영자가 DB를 직접 수정하거나 관리 서비스를 재시작하지 않고 Mold 화면에서 원인을 확인하고, 안전한 경우 복구하거나 전용 자원을 완전히 제거할 수 있어야 한다. 기존 장애 자원에도 적용한다.

| 관찰 사례 | 수량 | 필요한 동작 |
| --- | ---: | --- |
| SharedFS 초기화 중 `Allocated / OBSERVATION_PENDING / JOURNAL_MISSING` | 2 | 실제 VM과 초기 DATA 상태를 다시 조회하고 초기화 재개 또는 취소·삭제 |
| SharedFS 설정 변경 중 `RECOVERY_REQUIRED / OBSERVING` | 3 | 실제 적용 결과에 맞춰 완료·원복·재시도 또는 안전한 종료 후 삭제 |
| Kubernetes `NodeProvisioningFailed` | 2 | 부트스트랩 전 실패를 확인하고 생성 재시도 또는 전용 자원 정리 |
| 생성에 성공했지만 SharedFS·CSI에 의존하는 중지 클러스터 | 3 | 의존 관계를 안내하고 연결 해소 후 오프라인 정리 |

마지막 3건은 생성 실패 건수에 포함하지 않는다. 이전 정리 중 CSI 설정을 임시 변경하자 전용 키 프로필 검증이 실패했다. 제품에서는 원래 CSI 구성과 키 검증을 유지한다.

## 구현 범위

- [ ] SharedFS 생성 단계에서 작업 ID, 대상 VM·볼륨, 요청 구성과 마지막 확인 결과를 보존한다. 시스템 VM의 작업 기록이 없으면 실제 연결·초기화·서비스 상태를 대조한다. 적용된 작업은 중복 실행하지 않고 미실행이 확인된 단계만 재개한다. 기존 DATA를 재포맷하지 않는다.
- [ ] 설정 변경은 변경 전·요청·관측 구성을 비교한다. 부분 적용은 차이와 복구 선택지를 표시한다. 실행 중인 작업과 지연 응답을 구분하고 동일 작업의 종료를 확정한 후에만 잠금을 해제한다. 정상 정지와 DATA 분리 실패 시 삭제를 중단한다.
- [ ] Kubernetes 생성 실패의 근거를 비동기 작업 보관 주기와 분리한다. 과거 작업이 만료된 경우 생성 기록, 부트스트랩 여부, 엔드포인트, 노드·루트 디스크, 소유 정보를 교차 확인한다. 제어 노드가 준비되지 않은 경우에만 실행 불가능한 클러스터 내부 정리 단계를 생략하고 사유를 기록한다. 재개 불가 시 정리 후 재생성 경로를 제공한다.
- [ ] 중지 클러스터에서 PVC·서비스·외부 노드와 공유 네트워크를 점검한다. 전용 자원임이 확인된 항목만 기존 수명주기 경로로 회수한다. VM·디스크·전용 네트워크 규칙과 IP·전용 키·참조별 결과를 저장한다. 일부만 삭제된 `Destroying` 상태에서도 남은 단계부터 재시도한다.
- [ ] 기존 Mold 스타일의 별도 사전점검 결과 대화상자에 원인, 마지막 관측 시각, 실행 가능 작업, 삭제·보존 대상과 차단 해소 방법을 표시한다. DATA는 기본 보존하고 영구 삭제는 개별 선택, I/O 중단 및 손실 동의, 자원명 확인을 요구한다. 작업 ID로 진행 상황과 최종 결과를 다시 열 수 있게 한다.
- [ ] 서버에서 권한·소유권·작업 세대·활성 의존성을 실행 직전에 재검증한다. 진행 중이거나 소유 관계가 불명확하면 파괴적 처리를 차단한다. 감사 이벤트에 수행자·대상·단계·결과를 남기며 비밀값은 제외한다.

## 완료 기준

31번과 22번에서 각각 전용 시험 자원으로 아래 항목을 Mold UI에서 수행한다. 수동 SQL, SSH 복구, 직접 API 조작, 관리 서비스 재시작 없이 통과해야 한다. 환경별 화면, 작업 ID, 전후 자원 목록과 잔여 항목을 PR에 첨부한다.

- [ ] 초기화 기록 유실 시 재개와 취소 후 완전 삭제를 별도 자원으로 시험한다. 재개 후 NFS·SMB·iSCSI·NVMe 접속과 재시작 후 데이터 보존을 확인한다.
- [ ] 설정 변경의 미적용·완료 응답 유실·부분 적용을 구분한다. 복구 후 다음 변경이 가능하고 DATA 보존 및 선택 삭제 결과가 미리보기와 일치한다.
- [ ] 생성 작업 기록이 만료되고 제어 노드 루트가 준비되지 않은 경우 복구 또는 정리 후 재생성한다. 정상 생성된 클러스터의 단순 통신 장애는 생성 실패로 오인하지 않는다.
- [ ] 중지 클러스터와 혼합 CSI·수동 DATA, 삭제 중단 후 재시도, 중복 클릭, 권한 부족, 타 계정·공유 자원 보호를 시험한다. 원래 CSI 설정을 유지하고 키 소유권 불일치 시 차단한다.
- [ ] 완전 삭제 후 전용 자원과 활성 잠금이 남지 않고 같은 이름으로 재생성할 수 있다. 보존 대상과 다른 업무 자원의 식별자·데이터가 유지된다. 재현이 어려운 장애는 격리된 자동화 시험으로 보강하고 UI 미검증 항목을 별도로 표시한다.

## 구현 순서와 장애 처리

1. SharedFSCreationContext와 SharedFSServiceImpl에서 초기화 관측과 실행을 분리한다. StorageServiceConfigurationCoordinator와 함께 작업 소유자와 세대를 검사한다. 시간 초과만으로 실패나 취소를 확정하지 않는다.
2. KubernetesClusterDestroyWorker의 verifiedNodeProvisioningFailure와 prepareNodeRemoval에서 기존 생성 증거와 현재 자원 목록을 대조한다. 작업 조회 결과가 없다는 사실만으로 단계를 생략하지 않는다. KubernetesRuntimeKeyProfile의 검증은 유지한다.
3. 사전점검 결과에는 자원 UUID, 소유 근거, 실행할 단계, 보존 대상, 차단 원인과 상태 버전을 포함한다. 확인 시 상태가 달라지면 실행을 거부하고 바뀐 항목을 다시 보여 준다. 같은 요청을 재전송하면 기존 작업으로 연결한다.
4. 단계별 실행 결과를 영속화한다. 삭제 요청 뒤 응답이 유실되면 해당 UUID의 제거 여부를 다시 확인한다. 키 회수 등 후속 단계가 남아 있으면 상위 자원의 삭제 완료를 표시하지 않는다. 이름을 재사용한 다른 자원을 대신 삭제하지 않는다.

| 관측 결과 | 화면에서 제공할 선택 | 금지 동작 |
| --- | --- | --- |
| VM 응답 지연 또는 작업 실행 중 | 다시 확인, 작업 내역 | 중복 실행, 강제 잠금 해제 |
| 요청한 구성이 이미 적용됨 | 적용 결과 확정 | 초기 DATA 재생성 |
| 이전 구성 유지 또는 일부 적용 | 재시도, 가능한 경우 원복, 안전한 중단 | 불명확한 차이 덮어쓰기 |
| 전용 자원과 중단이 확인됨 | 보존 후 삭제, 선택한 전용 자원 완전 삭제 | 외부 자원 연쇄 삭제 |
| 소유권 불명 또는 사용 중 | 차단 근거와 관련 화면으로 이동 | 관리 권한만으로 검증 생략 |

단위 시험은 작업 만료, 지연 응답, 단계별 중단과 재진입을 포함한다. 통합 시험은 동일 대상에 대한 동시 요청, 상태 버전 충돌, 복구 중 프로세스 재기동 후 이력 복원을 포함한다.
