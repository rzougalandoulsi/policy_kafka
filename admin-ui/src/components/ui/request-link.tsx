import { Link } from 'react-router-dom';
import { cn, shortId } from '@/lib/utils';

/** A request id that opens the request view. */
export function RequestLink({
  id,
  short = false,
  className,
}: {
  id: string;
  short?: boolean;
  className?: string;
}) {
  return (
    <Link
      to={`/requests/${encodeURIComponent(id)}`}
      title={id}
      className={cn('mono text-xs text-primary hover:underline', className)}
    >
      {short ? shortId(id) : id}
    </Link>
  );
}
