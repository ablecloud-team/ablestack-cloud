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

# Epic #2197 Mold의 Kubernetes 스토리지 통합

## 책임

[상위 Epic #2197](https://github.com/ablecloud-team/ablestack-cloud/issues/2197)에서 Mold는 CSI ISO 프로파일을 소비하고, 클러스터의 설치 상태·권한·네트워크·스토리지 서비스 자원을 관리한다.

## 설치 및 운영 계약

- 기본 CKS ISO와 CSI 포함 ISO를 프로파일과 고정 digest로 구분한다. 지원 여부는 등록된 Kubernetes 버전과 실제 ISO 구성으로 판단한다.
- CKS 자동 설치와 기존 클러스터 수동 설치에서 CSI 권한의 허용 범위, 적용 시점, 검증 방법을 정의한다. CCM과 CSI가 사용하는 자격증명의 수명주기를 확인한다.
- 클러스터 생성 전 Pod CIDR이 관리 API, 게스트 네트워크, Service CIDR과 충돌하는지 점검한다. 권한 누락과 네트워크 중복을 각각 재현해 원인과 실패 시점을 식별할 수 있게 한다.
- SharedFS NFSv4는 export ID, 소비 네트워크, 허용된 워커, ACL·quota, Retain/Delete를 연결한다. 기존 export와 CSI가 만든 export의 소유권을 명시한다.

## 검증 및 릴리즈 의존성

CSI 저장소의 프로파일과 API 계약을 먼저 확정한다. 선택형 CSI ISO를 소비한 후 192 대역에서 등록·배포·재시작 및 실패 후 재시도를 검증한다. GFS2·RBD는 PVC, 워커 연결, backing pool, 쓰기 체크섬을 대조한다. SharedFS는 서로 다른 두 워커의 동시 읽기·쓰기를 확인한다.

검증에는 배포한 Mold 커밋, Kubernetes 버전, CSI 및 ISO digest, 자원 식별자, 임시 자원 정리 결과를 기록한다.
