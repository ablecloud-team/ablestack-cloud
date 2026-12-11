# 사용자 추가 API 회귀 방지 설계

관련 이슈 [#2215](https://github.com/ablecloud-team/ablestack-cloud/issues/2215)

조사 기준은 `ablestack-europa`의 `44cba374a7a`다. 기존 사용자 추가 수정은 PR #2214에 포함돼 있다. 이 문서는 배포본 확인과 후속 회귀 방지의 인수 조건을 정의한다.

## 현상과 확인 결과

기존 계정에 사용자를 추가하면 일부 Mold UI에서 `createAccount` 요청이 전송되어 서버가 계정 중복 오류를 반환한다. 계정 상세에서 사용자 화면으로 이동한 경우와 사용자 목록에서 계정을 직접 선택한 경우를 함께 검증한다.

- 수정 전 `user.js`는 사용자 추가의 권한과 동작을 `createUser`로 등록했지만, `AddUser.vue`의 실제 제출 핸들러는 `accounttype: 0`을 포함한 `createAccount`를 호출했다. 같은 핸들러는 사용자 생성 응답인 `createuserresponse.user`를 읽도록 되어 있었다. [수정 전 제출 코드](https://github.com/ablecloud-team/ablestack-cloud/blob/2515fb7c92050433f07c1e577e61639b42e08f58/ui/src/views/iam/AddUser.vue#L289-L389)
- `AccountManagerImpl`은 계정 생성 시 같은 도메인의 계정명이 이미 있으면 중복 오류를 반환한다. 사용자 생성은 `CreateUserCmd`를 통해 도메인과 계정명으로 기존 활성 계정을 찾고 그 계정에 사용자를 추가한다. 도메인 UUID가 생략되면 서버에서 ROOT를 사용한다. [계정 및 사용자 서버 로직](https://github.com/ablecloud-team/ablestack-cloud/blob/44cba374a7aef5fa62d28aaa238783f0c43b1e11/server/src/main/java/com/cloud/user/AccountManagerImpl.java#L2063-L2118)
- 2026-12-11에 병합된 #2214의 `da25179783a`가 실제 제출을 `createUser()`로 연결하고 `accounttype`을 제거했다. 최신 `ablestack-europa`에서 수정이 포함된 것을 확인했다. 사용자 제보 환경이 로드한 UI 번들과 요청은 확인이 필요하다. [선행 수정](https://github.com/ablecloud-team/ablestack-cloud/commit/da25179783a4d8615304f32177de131839e587d0)

## 개선 설계

1. **제출 경로와 요청 계약** — `AddUser.vue`의 기존 `createUser()` 경로에 버튼, Enter, Ctrl+Enter 제출을 모은다. 검증이 시작될 때부터 진행 상태를 잡아 연속 제출이나 키보드 이벤트와 버튼 클릭이 겹쳐도 요청을 한 번만 보낸다. `username`, `password`, `email`, `firstname`, `lastname`, `account`(계정명), `domainid`(도메인 UUID), 선택 입력인 `timezone`과 허용되는 경우의 `passwordchangerequired`를 전송한다. 새 계정을 추가하는 `AddAccount.vue`는 독립된 `createAccount` 경로로 검증한다.
2. **대상 계정·도메인** — 계정 상세에서 들어온 경우 URL의 계정·도메인 쌍을 사용한다. 일반 진입에서는 계정 선택기가 현재 도메인의 계정을 표시하도록 하고, 도메인 변경 시 이전 계정 선택을 지운다. 누락되거나 서로 다른 도메인의 조합은 제출 전에 안내한다. 루트 관리자의 ROOT·하위 도메인, 도메인 관리자의 관리 범위를 확인하고 서버의 권한 및 활성 계정 검증을 유지한다.
3. **결과 처리** — 정상 `createuserresponse.user`를 확인한 뒤 목록 갱신과 성공 알림을 표시한다. 생성 실패는 대화상자를 유지하고 서버 사유를 표시한다. SAML을 선택한 경우 사용할 IdP와 새 사용자 ID를 확인해 `authorizeSamlSso`를 호출한다. SAML 승인만 실패하면 사용자가 이미 추가됐음을 안내하고 사용자 상세의 SAML 설정에서 재시도할 수 있게 한다.
4. **배포 확인** — 제보 환경의 활성 UI 번들 빌드 커밋과 브라우저 네트워크 요청을 확인한다. `da25179783a`를 포함하는 빌드와 비교해 배포 또는 캐시 문제인지, 최신 코드에서도 재현되는지 판별하고 증거를 남긴다. API 요청 검증 기록에는 암호와 세션 값을 제외한다.

## 인수 조건

- [ ] 계정 상세에서 진입하거나 사용자 목록에서 계정을 직접 선택해도 제출당 POST `createUser`가 정확히 한 번 호출된다. 계정 UUID와 사용자 생성에 관계없는 필드는 요청에 포함되지 않는다.
- [ ] ROOT와 하위 도메인에 이름이 같은 계정을 각각 만든 뒤, 선택한 도메인의 계정에만 새 사용자가 추가된다. 사용자 수가 1명 늘고 계정 수와 기존 계정 ID는 유지된다.
- [ ] 도메인 변경, 대상 미선택 및 중복 클릭·Enter 입력을 검증한다. 중복 사용자명이나 서버의 권한 오류는 사용자에게 표시된다.
- [ ] 로컬 사용자 생성, 첫 로그인 암호 변경 옵션, SAML 승인 성공·실패 및 기존 계정 생성의 `createAccount` 동작을 검증한다.
- [ ] UI 테스트가 폼 제출에서 실제 API 이름과 요청 필드를 검증한다. 테스트 클러스터에서 활성 UI 빌드와 네트워크 요청을 확인해 결과를 기록한다.

## 회귀 테스트 구성

- `ui/tests/unit/views/iam`에서 `AddUser.vue`의 폼 제출과 API 호출을 연결해 검증한다. API 응답을 모의하고 계정 상세 진입과 일반 사용자 목록 진입의 계정명·도메인 UUID 쌍을 단언한다.
- 폼 검증 응답을 지연시킨 상태에서 두 번 제출해 생성 요청이 한 건만 실행되는지 확인한다. 폼 검증 오류와 서버 오류가 발생한 뒤에는 입력을 수정해 다시 제출할 수 있어야 한다.
- 성공 응답, 중복 사용자 오류, SAML 승인 실패의 목록 갱신·대화상자·알림 동작을 검증한다. 요청과 결과 증적의 비밀번호 및 세션 정보는 기록에서 제외한다.
