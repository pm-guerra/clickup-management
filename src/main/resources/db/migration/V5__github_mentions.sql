-- Mentions of Octo bot on GitHub pull requests: the repository (owner/name) and pull request they were made on. As
-- for ClickUp mentions, only ids are stored; the text is read from GitHub right before it's sent to the agent.
alter table octo_mention add column repo varchar(200);
alter table octo_mention add column pr_number integer;
