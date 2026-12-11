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

# 명시적 할당 정책을 보존하는 공유 볼륨 참조 설계

관련 이슈 #2217, #1427, #1428. 검토 대상은 GFS2의 falloc·RAW와 Glue의 off·RAW 공유 DATA 볼륨이다.

## 현재 동작과 원인

Mold의 `ui/src/utils/volumeEdit.js`에서 `volumePathEditReason`은 `volume.allocation.contractversion === '1'` 또는 `kvdoenable`이면 경로 입력을 숨긴다. `UpdateVolume.vue`는 이 조건에 따라 입력 대신 안내를 표시하고, 요청 생성과 제출 직전 재조회에도 같은 조건을 적용한다.

서버의 `VolumeApiServiceImpl.updateVolume`은 권한 확인 뒤 `validateAllocationIdentityMutation`을 호출한다. 경로·풀·체인·상태·볼륨 유형이 실제로 바뀌면 볼륨의 저장된 할당 계약을 조회하고, `VolumeAllocationPolicy.requireUnqualifiedLifecycle`이 명시적 계약을 거절한다. 이 제한은 #1427에서 도입됐다. 적합해 보이는 이미지의 경로만 새로 적어도, 기존 이미지에 대해 관측한 할당 결과가 다른 이미지에 붙을 수 있기 때문이다. 관리자 권한, VM의 정지 상태와 공유 볼륨 플래그는 이 계약 검사와 별도로 적용된다.

명시적 계약에는 설정으로 이 검사를 해제하는 경로가 없다. 기존 방식(Diplo 호환)으로 새로 만든 공유 볼륨에는 관리자 수동 경로 편집 흐름이 남아 있으나, 그 볼륨에는 이번 검토의 명시적 정책과 검증 이력이 부여되지 않는다. #1427의 오퍼링 변경 규칙은 명시적 계약과 기존 방식 사이의 전환도 거절한다. 파일의 볼륨 등록은 이미 관리 중인 원본의 재등록에 사용할 수 없다.

## 사용자 흐름

1. 관리자는 준비 상태의 공유 DATA 볼륨 상세에서 **공유 참조 만들기**를 선택한다.
2. Mold는 원본, 풀, 정책, 형식, 쓰기 캐시와 소유 범위를 읽기 전용으로 표시한다. 관리자는 참조 볼륨의 이름을 입력한다.
3. 성공 후 원본은 기존 볼륨으로 남고, 참조 볼륨은 별도 ID로 목록에 표시된다. 참조의 상세에서 원본 볼륨과 같은 이미지를 사용한다는 사실을 표시한다.
4. 원본과 참조 볼륨을 각각 대상 VM에 연결한다. 기존 연결 API와 작업 이력으로 양쪽 연결 결과를 확인한다. HA-02에서는 엄격한 호스트 분산 그룹을 적용한 두 VM으로 확인한다.

참조 생성에는 파일 경로 입력이 없다. 원본이 사라졌거나 조건이 바뀌면 서버 사유를 표시하고 원본을 다시 선택할 수 있게 한다.

## 서버와 데이터 계약

- 참조 생성은 Root Admin 전용의 별도 비동기 작업으로 제공한다. 입력은 원본 볼륨 UUID와 표시 이름으로 한정하고, 계정과 프로젝트 소유 범위는 원본에서 정한다. 원본에 대한 접근 권한을 확인하고 대상 VM 연결 시에도 기존 볼륨·VM 연결 권한을 검증한다.
- 원본은 Ready 상태의 검증된 독립 RAW DATA 볼륨이어야 한다. 공유 스토리지, 공유 볼륨 활성화, 캐시 none, 동일 Zone 및 풀, 지원되는 백엔드 조합을 확인한다. 암호화·압축/중복제거, 체인 기반 이미지, 스냅샷 기반 참조, 호스트 로컬 디스크, FT/DR 보호 중인 개체는 초기 지원 범위에서 제외한다. VM이 연결돼 있으면 현재 작업과 보호 상태를 함께 검증한다.
- 별도 볼륨 UUID에 원본의 정규 참조 ID를 영속화한다. 등록된 경로 문자열만 비교하지 않고 변경 전후의 원본과 같은 실물인지 확인한다. GFS2는 풀 아래의 실제 RAW 파일과 파일시스템 식별을, Glue는 동일 RBD 풀과 이미지 식별자를 사용한다. 서로 다른 호스트에서도 같은 풀 개체를 열 수 있음을 검증한다. 확인이 불충분하거나 식별자가 바뀌면 실패 처리한다.
- 원본을 잠근 뒤 조건을 재검증하고 참조 레코드와 볼륨 레코드를 한 트랜잭션에서 확정한다. 작업 재시도는 기존 실행 식별자로 조정한다. 중간 오류가 나면 참조·볼륨 레코드와 자원 카운터가 함께 복구되어야 한다.
- 참조에 원본의 정책·형식·논리 크기·캐시를 적용한다. API는 할당 증거의 출처를 원본 UUID로 표시하고, 기존 attach/VolumeTO 로직이 검증된 RAW를 사용하도록 유효한 정책과 저장소 식별자를 원본에서 해석한다. 참조 생성으로 새 이미지, 새 할당 영수증 또는 새 적용·관측 값이 생기지 않는다.
- 참조 볼륨은 접근 제어와 볼륨 개수에 포함한다. 물리 저장소의 사용량, 할당 및 배치 계산은 원본 이미지당 한 번만 반영한다. 참조가 원본의 리소스 한도를 우회하는 경로가 없도록 기존 자원 한도 정책과 응답 표기를 함께 검토한다.

## 연결과 수명주기

- 연결은 동일 Zone의 KVM VM과 원본 풀에 접근 가능한 호스트에서 수행한다. 기존 캐시·볼륨 상태·백업 및 보호 검사를 유지한다. 원본이나 참조에 대해 암묵적 풀 이동과 새 이미지 할당을 허용하지 않는다.
- 참조 분리 및 삭제는 해당 VM 연결과 참조 레코드만 정리한다. 연결 중인 참조는 기존 볼륨 분리·삭제 조건을 적용한다.
- 참조가 있으면 원본의 파괴적 삭제, 관리 해제, 확장, 이동, 오퍼링 변경, 스냅샷 복구, 복제 등 이미지 수명주기를 바꾸는 작업을 차단한다. UI와 서비스뿐 아니라 비동기 작업 실행 직전 및 직접 스토리지 경로에서도 같은 잠금과 검사를 적용한다.
- 마지막 참조를 해제한 뒤 원본 삭제는 기존 공유 이미지 정리 계약을 따른다. Mold 스토리지 브라우저에서는 관리 중인 원본이나 참조가 남은 이미지를 미등록 이미지로 취급하거나 삭제하지 않는다.
- 두 VM 연결은 동일 데이터에 대한 동시 쓰기 조정이나 자동 장애 전환을 제공하지 않는다. HA-02는 볼륨 연결, 같은 이미지 확인, 분리·정리를 검증한다. 서비스 인계와 쓰기 주체 확인은 후속 시나리오에서 검증한다.

## 검증 기준

| 대상 | 합격 기준 |
| --- | --- |
| GFS2 falloc·RAW와 Glue off·RAW | 서로 다른 두 KVM 호스트의 VM에 별도 볼륨 ID로 연결되고 실제 파일 또는 RBD 이미지 식별자가 같다. 물리 이미지는 각 환경에서 하나다. |
| 정책과 증거 | 원본의 요청·적용·관측 값이 유지된다. 참조 조회는 원본을 가리키며, 참조용 새 할당 영수증이 없다. 일반 볼륨 편집의 경로 변경 거절을 회귀 검증한다. |
| 권한과 상태 | 다른 소유 범위, 풀 식별 불일치, 지원 외 정책, 캐시 불일치, 보호 자원, 원본 삭제와의 경합은 참조나 물리 이미지를 만들기 전에 거절된다. |
| 재시도와 정리 | 마감된 작업 재조회, 중복 요청, 연결 중 실패, 참조 삭제 후 원본 유지 및 마지막 참조 해제를 검증한다. |
| 데이터 확인 | 먼저 한 VM에서만 검증 데이터를 기록하고 종료 또는 분리한다. 다른 VM에서 같은 데이터를 읽고, Mold·저장소 양쪽에서 같은 이미지 식별자를 확인한다. |

구현 후 변경 모듈의 빌드와 API·서비스·UI 회귀를 수행하고, 두 백엔드에서 검토 전용 리소스로 실환경 검증한다. 이 문서는 작업 계약과 합격 기준을 정의한다.
