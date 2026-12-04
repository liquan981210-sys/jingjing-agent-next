import type { CSSProperties, ReactNode } from 'react';

export type IconName =
  | 'search'
  | 'chevron-left'
  | 'close'
  | 'image'
  | 'trash'
  | 'link'
  | 'plus'
  | 'arrow-up';

export function UiIcon({
  name,
  size = 16,
  strokeWidth = 1.6,
  className,
  style,
}: {
  name: IconName;
  size?: number;
  strokeWidth?: number;
  className?: string;
  style?: CSSProperties;
}) {
  let body: ReactNode = null;
  switch (name) {
    case 'search':
      body = (
        <>
          <circle cx="8.5" cy="8.5" r="5.25" />
          <path d="m12.4 12.4 4.1 4.1" />
        </>
      );
      break;
    case 'chevron-left':
      body = <path d="m12.5 5-5 5 5 5" />;
      break;
    case 'close':
      body = <path d="m5 5 10 10M15 5 5 15" />;
      break;
    case 'image':
      body = (
        <>
          <rect x="3" y="4" width="14" height="12" rx="2" />
          <circle cx="7.5" cy="8.5" r="1.2" />
          <path d="m4.5 14 4-4 3 3 2.5-2.5 2.5 3.5" />
        </>
      );
      break;
    case 'trash':
      body = (
        <>
          <path d="M4.5 6h11M8 6V4.5h4V6M6.5 6l.5 9.5h6l.5-9.5" />
        </>
      );
      break;
    case 'link':
      body = (
        <path d="M8.5 11.5 11.5 8.5M7 9.5l-1.5 1.5a2.1 2.1 0 0 0 3 3L10 12.5M13 10.5l1.5-1.5a2.1 2.1 0 0 0-3-3L10 7.5" />
      );
      break;
    case 'plus':
      body = <path d="M10 4v12M4 10h12" />;
      break;
    case 'arrow-up':
      body = <path d="M10 16V4M5.5 8.5 10 4l4.5 4.5" />;
      break;
  }
  return (
    <svg
      aria-hidden="true"
      className={className}
      fill="none"
      height={size}
      stroke="currentColor"
      strokeLinecap="round"
      strokeLinejoin="round"
      strokeWidth={strokeWidth}
      style={style}
      viewBox="0 0 20 20"
      width={size}
    >
      {body}
    </svg>
  );
}
