/**
 * "메일 서버(메일 채널)가 없다" 안내 + 채널 화면으로 가는 링크(J41). 보고서 예약·다시 보내기(J40)가 쓴다 — 보고서 메일은 알람 통지 채널의
 * 메일 서버로 나간다(RP-D11). 링크는 System › 알림 채널의 "새 메일 채널" 패널을 바로 연다(`?new=email`).
 */
import { NO_MAIL_CHANNEL } from '../report/model.ts';
import { NEW_EMAIL_CHANNEL_HREF } from './model.ts';

export function NoMailChannel({ role }: { readonly role?: 'status' }) {
  return (
    <p className="acc-banner acc-banner--warn" role={role}>
      <span>
        {NO_MAIL_CHANNEL} <a href={NEW_EMAIL_CHANNEL_HREF}>메일 채널 만들기 — System › 알림 채널</a>
      </span>
    </p>
  );
}
