<#import "/layout/layout.ftl" as layout>
<@layout.page title="시스템 정보"
              section="system" group="setting" item="info"
              crumb=["System", "시스템 설정", "시스템 정보"]>

    <#-- 장비 이름 -->
    <div class="form-row">
        <div class="form-row__label">장비 이름</div>
        <div class="form-row__field"><span class="form-row__value">TMS.70.134</span></div>
    </div>
    <div class="form-row">
        <div class="form-row__label">새 장비 이름</div>
        <div class="form-row__field"><input type="text" class="f-input f-input--lg"></div>
    </div>

    <#-- 시간 -->
    <div class="form-section">
        <div class="form-section__title">시간</div>
    </div>
    <div class="form-row">
        <div class="form-row__label">현재 시간</div>
        <div class="form-row__field"><span class="form-row__value">${.now?string("yyyy-MM-dd HH:mm:ss")}</span></div>
    </div>
    <div class="form-row">
        <div class="form-row__label">표준 시간대</div>
        <div class="form-row__field">
            <select class="f-select f-input--lg">
                <option>(UTC+09:00) Seoul, Tokyo</option>
                <option>(UTC+00:00) UTC</option>
                <option>(UTC-08:00) Pacific Time</option>
            </select>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label">설정 방법</div>
        <div class="form-row__field">
            <label class="f-radio"><input type="radio" name="timeMethod" checked> 시간 서버와 동기화</label>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label form-row__label--indent">시간 서버 주소</div>
        <div class="form-row__field">
            <span class="f-required"><input type="text" class="f-input f-input--lg" value="203.248.240.103"></span>
            <a href="#" class="f-link">동기화</a>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label">&nbsp;</div>
        <div class="form-row__field">
            <label class="f-radio"><input type="radio" name="timeMethod"> 직접 입력</label>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label form-row__label--indent">날짜</div>
        <div class="form-row__field">
            <input type="text" class="f-input f-input--sm" value="${.now?string('yyyy-MM-dd')}">
            <button type="button" class="f-icon-btn" title="달력">📅</button>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label form-row__label--indent">시간</div>
        <div class="form-row__field">
            <input type="text" class="f-input f-input--sm" value="${.now?string('HH:mm:ss')}">
        </div>
    </div>

    <#-- 언어 -->
    <div class="form-section">
        <div class="form-section__title">언어</div>
    </div>
    <div class="form-row">
        <div class="form-row__label">언어</div>
        <div class="form-row__field">
            <select class="f-select f-input--md">
                <option>한국어(Korean)</option>
                <option>English</option>
                <option>日本語</option>
            </select>
        </div>
    </div>

    <#-- 장비 펌웨어 업그레이드 -->
    <div class="form-section">
        <div class="form-section__title">장비 펌웨어 업그레이드</div>
    </div>
    <div class="form-row">
        <div class="form-row__label">동시 업그레이드 최대 세션</div>
        <div class="form-row__field">
            <span class="f-required"><input type="text" class="f-input f-input--num" value="20"></span>
            <span class="f-suffix">개</span>
        </div>
    </div>

    <#-- 터미널 로그인 배너 -->
    <div class="form-section">
        <div class="form-section__title">터미널 로그인 배너</div>
    </div>
    <div class="form-row">
        <div class="form-row__label">사용 여부</div>
        <div class="form-row__field">
            <label class="f-check"><input type="checkbox"> 사용</label>
        </div>
    </div>
    <div class="form-row">
        <div class="form-row__label">&nbsp;</div>
        <div class="form-row__field">
            <textarea class="f-textarea"></textarea>
        </div>
    </div>

</@layout.page>
