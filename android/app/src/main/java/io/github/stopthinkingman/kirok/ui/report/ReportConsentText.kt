package io.github.stopthinkingman.kirok.ui.report

/** How long reports are kept. The consent text and every document say these numbers (ReportWordingTest). */
object ReportRetention {
    /** Counted from the last occurrence. An app of GitHub cannot delete issues: the owner of the repository does it by hand. */
    const val ISSUE_DAYS = 90
    /** Counted from the last occurrence. The relay deletes by itself. */
    const val LEDGER_DAYS = 30
    const val REPORT_ID_HOURS = 24
    /** What the relay deleted can be brought back for this long (point in time recovery of its storage). */
    const val RECOVERY_DAYS = 30
    /** Counted from the day the developer had Claude read a record: what Anthropic says of accounts that do not give their data for training. */
    const val CLAUDE_DAYS = 30
}

/**
 * What the user agrees to when error reports are turned on. When more is sent than this says, the text changes and
 * [io.github.stopthinkingman.kirok.report.ReportConsent.VERSION] goes up. PRIVACY_POLICY.md says the same.
 */
object ReportConsentText {
    const val TITLE = "오류 자동 보고를 켤까요?"

    const val WHY = "앱이 꺼지거나 전사·요약·백업 같은 작업이 실패하면 원인을 찾는 데 필요한 최소한의 기술 정보만 개발자에게 보냅니다."
    const val SENT = "앱 버전, 안드로이드 버전, 기기의 제조사·모델명·프로세서 종류, 오류 종류와 코드, 오류가 난 코드 위치, 그때 하던 작업과 전사 모델, 발생한 날짜와 횟수."
    const val NOT_SENT = "전사문, 녹음, 요약, 파일 이름, API 키, 화자 이름, 입력한 글, 계정 정보."
    const val WHERE = "개발자가 운영하는 중계 서버(Cloudflare)를 거쳐 개발자의 비공개 GitHub 저장소에 저장됩니다. " +
        "개발자는 원인을 찾을 때 저장된 기록을 AI인 Claude(Anthropic)에 읽힐 수 있습니다. 보고는 국외로 이전됩니다. " +
        "전송 과정에서 IP 주소가 Cloudflare에 전달되지만 개발자는 저장하지 않습니다."
    const val FREE = "기기를 구분하는 번호는 만들지 않습니다. 켜지 않아도 앱의 모든 기능을 쓸 수 있고, 언제든 설정에서 끌 수 있습니다."

    const val KEPT = "GitHub 기록은 마지막 발생 뒤 최대 ${ReportRetention.ISSUE_DAYS}일, 중계 서버 기록은 ${ReportRetention.LEDGER_DAYS}일. " +
        "Claude가 읽은 내용은 Anthropic에 읽은 날부터 ${ReportRetention.CLAUDE_DAYS}일 남을 수 있습니다."

    /** Heading and text, in the order shown. */
    val SUMMARY = listOf("보내는 것" to SENT, "보내지 않는 것" to NOT_SENT, "어디로" to WHERE, "보관" to KEPT)

    /** Right above the button, wherever that is. */
    const val AGREE = "켜기를 누르면 위 정보의 수집과 국외 이전에 동의합니다."

    const val DETAILS_OPEN = "자세히"
    const val DETAILS_CLOSE = "접기"

    const val RETENTION = "GitHub의 오류 기록은 그 오류가 마지막으로 발생한 뒤 최대 ${ReportRetention.ISSUE_DAYS}일까지 보관하고 개발자가 직접 지웁니다. " +
        "Claude가 읽은 내용은 Anthropic에 읽은 날부터 ${ReportRetention.CLAUDE_DAYS}일 남을 수 있고, 약관 위반으로 분류된 내용 등은 Anthropic의 방침에 따라 더 오래 남을 수 있습니다. " +
        "개발자 PC의 AI 작업 기록에도 ${ReportRetention.ISSUE_DAYS}일보다 오래 남을 수 있습니다. " +
        "중계 서버의 기록은 마지막 발생 ${ReportRetention.LEDGER_DAYS}일 뒤 자동으로 지워지고, 보고마다 붙는 임의 번호는 ${ReportRetention.REPORT_ID_HOURS}시간 뒤 지워집니다. " +
        "중계 서버에서 지운 기록도 Cloudflare의 복구 기능에 최대 ${ReportRetention.RECOVERY_DAYS}일 더 남을 수 있습니다."

    /** The five items of a transfer abroad on consent, for all three recipients. */
    val DETAILS = listOf(
        "1. 이전되는 항목" to
            "Cloudflare와 GitHub: 보고 형식 번호, 보고 종류, 앱 버전과 버전 번호, 배포판, 빌드 번호, 안드로이드 버전, 프로세서 종류, 제조사, 모델명, " +
            "오류가 난 기능, 오류 코드, HTTP 상태 번호, 전사 모델 이름, 앱이 꺼질 때 하던 작업, 종료 사유와 신호 번호, 예외 종류 이름(최대 3개), " +
            "오류가 난 코드 위치(클래스·메서드 이름과 위치 번호, 최대 30줄), 같은 오류가 난 횟수, 날짜(UTC, 시각은 보내지 않음).\n" +
            "GitHub에는 중계 서버가 위 항목으로 만든 값도 갑니다: 같은 오류를 묶는 값, 누적 건수, 처음과 마지막 발생 날짜, 버전별·기기별·종료 사유별 건수.\n" +
            "Cloudflare만: 보고마다 새로 만드는 임의 번호(같은 보고를 두 번 세지 않으려는 것으로, 기기나 사람을 구분하지 않음), IP 주소, 앱 이름과 버전이 적힌 접속 정보.\n" +
            "Anthropic: GitHub에 저장된 기록 가운데 조사에 필요한 것. IP 주소와 임의 번호는 가지 않습니다.",
        "2. 이전되는 국가, 시기와 방법" to
            "시기와 방법: 켜 둔 동안 오류가 생기면 약 15분 뒤, 또는 다음에 앱을 시작하고 약 30초 뒤에 암호화된 인터넷 연결(HTTPS)로 보냅니다. " +
            "Wi‑Fi를 기다리거나 전송에 실패하면 더 늦어질 수 있습니다. " +
            "Anthropic에는 개발자가 오류를 조사할 때 암호화된 인터넷 연결(HTTPS)로 보냅니다.\n" +
            "Cloudflare: 중계 서버의 기록은 미국에 저장하도록 지정합니다. 전송은 가까운 데이터센터에서 처리될 수 있습니다" +
            "(2026-12-24 확인 기준 133개 국가·지역, 전체 목록 www.cloudflare.com/network). " +
            "Cloudflare가 밝힌 주 보관지는 미국과 유럽경제지역(${Countries.EEA})이고, 계열사와 재위탁 업체는 그 밖에 ${Countries.CLOUDFLARE}에도 있습니다.\n" +
            "GitHub: 미국을 비롯해 GitHub가 공개한 재위탁 업체와 계열사 목록의 국가(2026-12-24 확인: ${Countries.GITHUB}).\n" +
            "Anthropic: 미국을 비롯해 Anthropic이 공개한 재위탁 업체 목록의 국가(2026-12-24 확인: ${Countries.ANTHROPIC}). " +
            "목록에 있는 클라우드·네트워크·보안 업체(${Countries.WORLDWIDE})는 국가가 \"전 세계\"로 적혀 있습니다.\n" +
            "세 회사는 이 밖의 국가에서도 처리할 수 있다고 밝히고 있습니다.",
        "3. 받는 곳과 연락처" to
            "Cloudflare, Inc. (101 Townsend St., San Francisco, CA 94107, USA, dpo@cloudflare.com)\n" +
            "GitHub, Inc. (88 Colin P. Kelly Jr. St., San Francisco, CA 94107, USA, dpo@github.com)\n" +
            "Anthropic PBC (548 Market St, PMB 90375, San Francisco, CA 94104, USA, dpo@anthropic.com)\n" +
            "세 회사는 받은 정보를 각자의 개인정보처리방침에 따라 처리합니다.",
        "4. 목적과 보유 기간" to
            "목적: 앱 오류의 원인을 찾아 고치고, 중계 서버의 남용을 막기 위해서입니다.\n보유 기간: $RETENTION " +
            "전송 과정에서 Cloudflare가 처리하는 IP 주소와 접속 정보의 보관은 Cloudflare의 방침을 따릅니다.",
        "5. 거부하는 방법과 효과" to
            "켜지 않으면 아무것도 보내지 않습니다. 켠 뒤에는 설정 > 개인정보 > 오류 자동 보고에서 끄면 되고, 끄는 즉시 대기 중인 보고를 지우고 더 보내지 않습니다. " +
            "거부해도 앱 기능에 제한이 없습니다. 이미 보낸 보고에는 기기나 사람을 구분하는 번호가 없어 특정인의 보고를 찾아 지워 달라는 요청은 이행할 수 없습니다.",
    )

    /** From the lists the companies publish, read on 2026-12-24. To be read again before each release that changes them. */
    object Countries {
        const val EEA = "그리스, 네덜란드, 노르웨이, 덴마크, 독일, 라트비아, 루마니아, 룩셈부르크, 리투아니아, 리히텐슈타인, 몰타, 벨기에, 불가리아, 스웨덴, 스페인, " +
            "슬로바키아, 슬로베니아, 아이슬란드, 아일랜드, 에스토니아, 오스트리아, 이탈리아, 체코, 크로아티아, 키프로스, 포르투갈, 폴란드, 프랑스, 핀란드, 헝가리"
        const val CLOUDFLARE = "영국, 스위스, 캐나다, 멕시코, 아랍에미리트, 인도, 싱가포르, 말레이시아, 일본, 호주, 대한민국"
        const val GITHUB = "미국, 캐나다, 멕시코, 칠레, 브라질, 영국, 네덜란드, 독일, 프랑스, 벨기에, 스페인, 스웨덴, 노르웨이, 아이슬란드, 스위스, 인도, 싱가포르, 일본, 호주"
        const val ANTHROPIC = "미국, 캐나다, 영국, 남아프리카공화국"
        const val WORLDWIDE = "Google, Amazon, Microsoft, Cloudflare, Intuition Machines"
    }

    // Settings > 개인정보
    const val ROW = "오류 자동 보고"
    const val ROW_WAITING = "보낼 내용 보기"
    const val ROW_CLEAR = "대기 중인 보고 지우기"
    const val FOOTER = "켠 경우에만 오류 종류와 코드 위치 같은 기술 정보를 개발자에게 보냅니다. 전사문·녹음·요약은 보내지 않습니다. 끄면 대기 중인 보고를 바로 지웁니다."
    const val WAITING_NONE = "대기 중인 보고가 없습니다."
    const val WAITING_NOTE = "아래 내용이 그대로 전송됩니다."
    const val CLEARED = "대기 중인 보고를 지웠습니다"
    const val TURN_ON = "켜기"
    const val CANCEL = "취소"

    // Onboarding, a step of its own after the required consent
    const val STEP = "오류 자동 보고 (선택)"
    const val STEP_TITLE = "오류를 고치는 데 도움을 줄까요?"
    const val STEP_SKIP = "건너뛰기"
    const val STEP_NOTE = "건너뛰면 꺼진 채로 두고 아무것도 보내지 않습니다. 나중에 설정 > 개인정보에서 켤 수 있습니다."
}
