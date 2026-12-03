import { useState } from 'react';
import { toast } from 'sonner';
import { ApiError, describeError } from '@/api/client';
import { useDecideApproval } from '@/api/hooks';
import type {
  ApprovalCaseView,
  ApprovalDecisionBody,
  ApprovalRequirementView,
  ApprovalVerdict,
} from '@/api/types';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent } from '@/components/ui/dialog';
import { Field, Select, Textarea, fieldProps } from '@/components/ui/form';

const ALL = '';

/**
 * Records an APPROVE or REJECT vote. Mount it only while it is open: the idempotency key is generated once per
 * mount, so repeating the same click (double click, retry after a lost answer) records one vote.
 */
export function DecisionDialog({
  approval,
  action,
  decidable,
  onClose,
}: {
  approval: ApprovalCaseView;
  action: ApprovalVerdict;
  /** Requirements the caller may vote on. */
  decidable: ApprovalRequirementView[];
  onClose: () => void;
}) {
  const decide = useDecideApproval(approval.id);
  const [idempotencyKey] = useState(() => crypto.randomUUID());
  const [requirementId, setRequirementId] = useState(ALL);
  const [comment, setComment] = useState('');
  const [commentError, setCommentError] = useState<string | undefined>();
  const [refusal, setRefusal] = useState<{ code: string; message: string } | null>(null);
  const reject = action === 'REJECT';

  const submit = async () => {
    const text = comment.trim();
    if (reject && !text) {
      setCommentError('A comment is required to reject');
      return;
    }
    setCommentError(undefined);
    setRefusal(null);
    const body: ApprovalDecisionBody = {
      action,
      requirementId: requirementId || undefined,
      // The digest this page showed: the vote is refused if the case is bound to another target.
      expectedTargetDigest: approval.targetDigest,
      comment: text || undefined,
    };
    try {
      await decide.mutateAsync({ body, idempotencyKey });
      toast.success(reject ? 'Rejection recorded' : 'Approval recorded');
      onClose();
    } catch (e) {
      if (e instanceof ApiError) setRefusal({ code: e.code, message: e.message });
      else setRefusal({ code: 'ERROR', message: describeError(e) });
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && !decide.isPending && onClose()}>
      <DialogContent
        title={reject ? 'Reject this approval?' : 'Approve?'}
        description={
          reject
            ? 'The rejection is recorded with your comment. You cannot change it to an approval afterwards.'
            : 'Your approval counts towards the quorum of each requirement you vote on.'
        }
        footer={
          <>
            <Button variant="secondary" onClick={onClose} disabled={decide.isPending}>
              Cancel
            </Button>
            <Button
              variant={reject ? 'danger' : 'primary'}
              onClick={() => void submit()}
              loading={decide.isPending}
            >
              {reject ? 'Reject' : 'Approve'}
            </Button>
          </>
        }
      >
        <div className="flex flex-col gap-4">
          <Field
            id="decision-requirement"
            label="Requirement"
            hint="By default the vote is recorded on every requirement you may decide."
          >
            <Select
              id="decision-requirement"
              value={requirementId}
              onChange={(e) => setRequirementId(e.target.value)}
              disabled={decide.isPending}
            >
              <option value={ALL}>All requirements I may decide ({decidable.length})</option>
              {decidable.map((r) => (
                <option key={r.requirementId} value={r.requirementId}>
                  {r.requirementId}
                </option>
              ))}
            </Select>
          </Field>
          <Field
            id="decision-comment"
            label="Comment"
            required={reject}
            error={commentError}
            hint={reject ? 'Tell the requester why.' : 'Optional.'}
          >
            <Textarea
              {...fieldProps('decision-comment', commentError, true)}
              value={comment}
              onChange={(e) => setComment(e.target.value)}
              rows={3}
              maxLength={2000}
              disabled={decide.isPending}
            />
          </Field>
          {refusal && (
            <div role="alert" className="rounded-md bg-danger-bg px-3 py-2 text-sm text-danger">
              <p className="mono text-xs font-medium">{refusal.code}</p>
              <p>{refusal.message}</p>
            </div>
          )}
        </div>
      </DialogContent>
    </Dialog>
  );
}
