import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Button } from '@/components/ui/button';
import { Card, CardBody } from '@/components/ui/card';
import { Field, Input } from '@/components/ui/form';
import { PageHeader } from '@/components/ui/page';

/** The API has no request listing; a request is opened by its id. */
export function RequestLookupPage() {
  const navigate = useNavigate();
  const [id, setId] = useState('');
  return (
    <>
      <PageHeader
        title="Requests"
        description="Open a request by its id to see its status, plans, findings and decisions. Request ids are shown on the approvals and audit pages, and in the answer to a manifest submission."
      />
      <Card className="max-w-xl">
        <CardBody>
          <form
            className="flex flex-col gap-3"
            onSubmit={(e) => {
              e.preventDefault();
              const v = id.trim();
              if (v) navigate(`/requests/${encodeURIComponent(v)}`);
            }}
          >
            <Field id="request-id" label="Request id">
              <Input
                id="request-id"
                value={id}
                onChange={(e) => setId(e.target.value)}
                placeholder="req-…"
                className="mono"
                spellCheck={false}
              />
            </Field>
            <div>
              <Button type="submit" disabled={!id.trim()}>
                Open request
              </Button>
            </div>
          </form>
        </CardBody>
      </Card>
    </>
  );
}
