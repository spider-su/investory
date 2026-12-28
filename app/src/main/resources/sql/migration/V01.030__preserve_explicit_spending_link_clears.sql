-- An unlinked booking has no assignment row. An explicit owner clear keeps an empty row so
-- neither import rules nor retrospective rules can silently restore the link.
ALTER TABLE investory.bank_spending_assignment
    DROP CONSTRAINT bank_spending_assignment_check;
